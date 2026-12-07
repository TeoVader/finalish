package dev.finalish.core.transfer

import dev.finalish.core.model.UploadUrl
import dev.finalish.testing.FakeFrameio.Companion.data
import dev.finalish.testing.ViewModelTest
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * An upload that can no longer resume, or that the user cancels, only deletes its file on
 * Frame.io once Frame.io says it is incomplete: a complete file (and its comments) is kept.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RemoteUploadTest : ViewModelTest() {
    private val status = "GET accounts/acc/files/r1/status"
    private val delete = "DELETE accounts/acc/files/r1"

    private fun status(complete: Boolean) =
        frameio.on(status, data("""{"id":"r1","upload_complete":$complete,"upload_failed":false}"""))

    private fun deleted() = delete in frameio.calls

    private fun upload(
        partsCreatedAt: Long? = 0L,
        state: TransferState = TransferState.Queued,
        remote: String? = "r1",
    ) = UploadItem(
        id = "u1", accountId = "acc", folderId = "f1", uri = "file:///clip.mov", name = "clip.mov",
        mimeType = "video/quicktime", totalBytes = 100, doneBytes = 40, state = state, remoteFileId = remote,
        partUrls = listOf(UploadUrl(url = "https://s3/p1", size = 100)), partsCreatedAt = partsCreatedAt,
    )

    // ---- Resuming in UploadWorker ------------------------------------------------------------------

    @Test fun `fresh part URLs resume the same file without asking Frame io`() {
        val now = 1_000_000L
        val u = upload(partsCreatedAt = now - 60_000)
        assertTrue(u.canResume(now))
        assertNull(u.staleRemoteFile(now))
    }

    @Test fun `part URLs older than the resume window leave a stale file to check`() {
        val now = UploadWorker.RESUME_WINDOW_MS + 10_000
        val u = upload(partsCreatedAt = 0L)
        assertFalse(u.canResume(now))
        assertEquals("r1", u.staleRemoteFile(now))
    }

    @Test fun `rejected part URLs leave a stale file to check`() {
        // A 403 or 404 from storage sets partsCreatedAt to 0.
        assertEquals("r1", upload(partsCreatedAt = 0L).staleRemoteFile(UploadWorker.RESUME_WINDOW_MS))
    }

    @Test fun `a first attempt has no file to check`() {
        val u = upload(remote = null).copy(partUrls = null, partsCreatedAt = null)
        assertFalse(u.canResume(0))
        assertNull(u.staleRemoteFile(0))
    }

    @Test fun `a stale file that is complete on Frame io is kept`() = runBlocking {
        status(complete = true)
        assertEquals(RemoteUpload.Complete, frameio.api.discardIfIncomplete("acc", "r1"))
        assertFalse(deleted())
    }

    @Test fun `a stale file that is incomplete is deleted so the upload starts over`() = runBlocking {
        status(complete = false)
        frameio.on(delete, "", code = 204)
        assertEquals(RemoteUpload.Incomplete, frameio.api.discardIfIncomplete("acc", "r1"))
        assertTrue(deleted())
    }

    @Test fun `a stale file already gone from Frame io is not deleted again`() = runBlocking {
        // No route: the status answers 404.
        assertEquals(RemoteUpload.Gone, frameio.api.discardIfIncomplete("acc", "r1"))
        assertFalse(deleted())
    }

    @Test fun `when Frame io cannot be asked nothing is deleted and the upload retries`() = runBlocking {
        frameio.on(status, """{"errors":[{"detail":"Unavailable"}]}""", code = 503)
        try {
            frameio.api.discardIfIncomplete("acc", "r1")
            fail("expected the status error to surface")
        } catch (e: retrofit2.HttpException) {
            // The worker retries on this (with backoff) instead of starting over.
            assertTrue(e.isTransient())
        }
        assertFalse(deleted())
    }

    @Test fun `no answer from Frame io deletes nothing`() = runBlocking {
        for ((code, transient) in listOf(401 to false, 403 to false, 429 to true, 500 to true)) {
            frameio.on(status, """{"errors":[{"detail":"No"}]}""", code = code)
            try {
                frameio.api.discardIfIncomplete("acc", "r1")
                fail("expected $code to surface")
            } catch (e: retrofit2.HttpException) {
                assertEquals(code, e.code())
                assertEquals("$code", transient, e.isTransient())
            }
        }
        assertFalse(deleted())
    }

    @Test fun `a network drop while asking deletes nothing and is retried`() = runBlocking {
        frameio.offline(status)
        try {
            frameio.api.discardIfIncomplete("acc", "r1")
            fail("expected the drop to surface")
        } catch (e: java.io.IOException) {
            assertTrue(e.isTransient())
        }
        assertFalse(deleted())
    }

    @Test fun `a status without upload_complete counts as unknown, not incomplete`() = runBlocking {
        for (body in listOf("""{"id":"r1"}""", """{"id":"r1","upload_complete":null}""")) {
            frameio.on(status, data(body))
            try {
                frameio.api.discardIfIncomplete("acc", "r1")
                fail("expected an unknown status to surface for $body")
            } catch (e: java.io.IOException) {
                assertTrue(e.isTransient())
            }
        }
        assertFalse(deleted())
    }

    @Test fun `a file gone for good (410) is not deleted again`() = runBlocking {
        frameio.on(status, """{"errors":[{"detail":"Gone"}]}""", code = 410)
        assertEquals(RemoteUpload.Gone, frameio.api.discardIfIncomplete("acc", "r1"))
        assertFalse(deleted())
    }

    @Test fun `stale file edge cases`() {
        val now = UploadWorker.RESUME_WINDOW_MS * 2
        // Never got its part URLs (created, then killed): nothing to resume nor check.
        assertNull(upload().copy(partUrls = null).staleRemoteFile(now))
        // No time noted: can't tell how fresh the URLs are, so they count as stale.
        assertEquals("r1", upload(partsCreatedAt = null).staleRemoteFile(now))
        // Exactly at the window's end: stale.
        assertEquals("r1", upload(partsCreatedAt = now - UploadWorker.RESUME_WINDOW_MS).staleRemoteFile(now))
        assertNull(upload(partsCreatedAt = now - UploadWorker.RESUME_WINDOW_MS + 1).staleRemoteFile(now))
        // A clock set back (created "in the future"): still resumable rather than started over.
        assertNull(upload(partsCreatedAt = now + 60_000).staleRemoteFile(now))
    }

    @Test fun `a rejected part whose file turns out complete finishes instead of sending it again`() = runBlocking {
        // Storage answered 403 or 404 (PartRejected, retried): the worker zeroes partsCreatedAt.
        assertTrue(UploadWorker.worthRetrying(0, UploadWorker.PartRejected(404)))
        val rejected = upload(partsCreatedAt = 0L)
        status(complete = true)
        assertEquals("r1", frameio.api.completedStaleFile(rejected, now = System.currentTimeMillis()) { true })
        assertFalse(deleted())
    }

    @Test fun `a rejected part whose file is incomplete starts over`() = runBlocking {
        status(complete = false)
        frameio.on(delete, "", code = 204)
        assertNull(frameio.api.completedStaleFile(upload(partsCreatedAt = 0L), now = System.currentTimeMillis()) { true })
        assertTrue(deleted())
    }

    @Test fun `transient failures are retried eight times, then the upload fails`() {
        val drop = java.io.IOException("drop")
        assertEquals((0 until 8).toList(), (0..20).filter { UploadWorker.worthRetrying(it, drop) })
        assertFalse(UploadWorker.worthRetrying(0, IllegalStateException("bug")))
        assertFalse(UploadWorker.worthRetrying(0, retrofit2.HttpException(retrofit2.Response.error<Unit>(400, "".toResponseBody()))))
    }

    // ---- Cancelling (TransferManager.cancelUpload) ------------------------------------------------

    private var stores = 0

    private fun store(item: UploadItem = upload(state = TransferState.Running).copy(workId = "run-1")): TransferStore {
        // A folder of its own: an earlier store's save (made in the background) must not be read back.
        val store = TransferStore(app.filesDir.resolve("remote-upload-test-${stores++}").apply { deleteRecursively() })
        store.addUpload(item)
        return store
    }

    private fun parts(n: Int) = List(n) { UploadUrl(url = "https://s3/p$it", size = 10) }

    /** TransferManager.cancelUpload's steps: marks it cancelled and saves the file to check. */
    private fun TransferStore.cancel(id: String = "u1"): PendingDiscard {
        val d = markCancelled(id)!!.discard()!!
        assertTrue(addDiscard(d))
        return d
    }

    @Test fun `cancelling marks it cancelled, forgets the file and takes it from the running worker`() {
        val store = store()
        val c = store.markCancelled("u1")!!
        assertEquals("r1", c.remoteFileId)
        val u = store.upload("u1")!!
        assertEquals(TransferState.Cancelled, u.state)
        assertNull(u.remoteFileId)
        assertNull(u.partUrls)
        assertEquals(c.token, u.workId)
        // The worker that was running can no longer write (Done, Queued, progress), and neither can
        // one with no id: the token is not null.
        assertFalse(u.ownedBy("run-1"))
        assertTrue(u.copy(workId = null).ownedBy("run-1"))
        assertFalse(store.markDone("u1", "r1") { it.ownedBy("run-1") && it.state != TransferState.Cancelled })
        assertEquals(TransferState.Cancelled, store.upload("u1")!!.state)
    }

    @Test fun `cancelling an upload that just finished changes nothing`() {
        val store = store()
        // The worker notes it done first; the cancel then finds it finished.
        assertTrue(store.markDone("u1", "r1") { it.ownedBy("run-1") })
        assertNull(store.markCancelled("u1"))
        val u = store.upload("u1")!!
        assertEquals(TransferState.Done, u.state)
        assertEquals("r1", u.remoteFileId)
        assertNull(u.error)
    }

    @Test fun `cancelling once every part went through lets it finish`() {
        val store = store(upload(state = TransferState.Running).copy(workId = "run-1", partUrls = parts(2), doneParts = listOf(1, 0)))
        assertNull(store.markCancelled("u1"))
        assertEquals(TransferState.Running, store.upload("u1")!!.state)
        assertTrue(store.markDone("u1", "r1") { it.ownedBy("run-1") })
    }

    @Test fun `a cancel with many parts missing still hands the file over for the delayed check`() {
        // Noted parts can lag behind the ones storage accepted (killed before the save, or parts
        // landing after the cancel): however many look missing, the cancel never deletes at once,
        // it leaves the file to discardCancelledUpload after the grace period.
        val store = store(upload(state = TransferState.Running).copy(partUrls = parts(10), doneParts = listOf(0)))
        assertEquals("r1", store.markCancelled("u1")!!.remoteFileId)
        assertFalse(deleted())
    }

    @Test fun `cancelling an import keeps its file`() {
        val store = store(upload(state = TransferState.Running).copy(remoteSource = "https://example.com/clip.mov", partUrls = null))
        val c = store.markCancelled("u1")!!
        assertNull(c.remoteFileId)
        assertEquals("r1", store.upload("u1")!!.remoteFileId)
    }

    @Test fun `a cancelled, failed or done upload cannot be cancelled again`() {
        for (state in listOf(TransferState.Cancelled, TransferState.Failed, TransferState.Done)) {
            val store = store(upload(state = state))
            assertNull(store.markCancelled("u1"))
            assertEquals(state, store.upload("u1")!!.state)
        }
    }

    @Test fun `cancelling deletes the half-made file`() = runBlocking {
        status(complete = false)
        frameio.on(delete, "", code = 204)
        val store = store()
        assertTrue(discardCancelledUpload(frameio.api, store, store.cancel()))
        assertTrue(deleted())
        assertEquals(TransferState.Cancelled, store.upload("u1")!!.state)
    }

    @Test fun `cancelling after every part went through keeps the file and shows it done`() = runBlocking {
        status(complete = true)
        val store = store(upload(state = TransferState.Running).copy(error = "earlier"))
        var completed = false
        discardCancelledUpload(frameio.api, store, store.cancel()) { _, markDone -> completed = markDone() }
        assertTrue(completed)
        assertFalse(deleted())
        val u = store.upload("u1")!!
        assertEquals(TransferState.Done, u.state)
        assertEquals("r1", u.remoteFileId)
        assertEquals(100L, u.doneBytes)
        assertNull(u.error)
    }

    @Test fun `cancelling without an answer leaves the file alone`() = runBlocking {
        val store = store()
        val c = store.cancel()
        // False: asked again later (DiscardWorker retries).
        for (code in listOf(401, 403, 429, 503)) {
            frameio.on(status, """{"errors":[{"detail":"No"}]}""", code = code)
            assertFalse(discardCancelledUpload(frameio.api, store, c) { _, _ -> fail("not complete") })
        }
        frameio.on(status, data("""{"id":"r1"}"""))
        assertFalse(discardCancelledUpload(frameio.api, store, c) { _, _ -> fail("not complete") })
        frameio.offline(status)
        assertFalse(discardCancelledUpload(frameio.api, store, c) { _, _ -> fail("not complete") })
        assertFalse(deleted())
        assertEquals(TransferState.Cancelled, store.upload("u1")!!.state)
    }

    @Test fun `a complete file does not override a retry started meanwhile`() = runBlocking {
        status(complete = true)
        val store = store()
        val c = store.cancel()
        // Retry: TransferManager.enqueueUpload hands it to a new run.
        store.updateUpload("u1") { it.copy(state = TransferState.Queued, workId = "run-2") }
        assertTrue(discardCancelledUpload(frameio.api, store, c) { _, _ -> fail("no longer the cancel's upload") })
        assertFalse(store.markDone("u1", "r1") { it.workId == c.token })
        assertEquals(TransferState.Queued, store.upload("u1")!!.state)
        assertNull(store.upload("u1")!!.remoteFileId)
    }

    @Test fun `a cancel's file still named by an upload is never deleted`() = runBlocking {
        // Killed with the discard saved but not the cancel: the upload is back, queued to resume into r1.
        status(complete = false)
        frameio.on(delete, "", code = 204)
        val store = store()
        val d = store.cancel()
        store.updateUpload("u1") { upload(state = TransferState.Queued).copy(workId = "run-2") }
        assertTrue(discardCancelledUpload(frameio.api, store, d) { _, _ -> fail("not complete") })
        assertFalse(deleted())
        // Once nothing names it, the same check deletes it.
        store.updateUpload("u1") { it.copy(remoteFileId = null) }
        assertTrue(discardCancelledUpload(frameio.api, store, d) { _, _ -> fail("not complete") })
        assertTrue(deleted())
    }

    @Test fun `a complete file does not override a second cancel`() = runBlocking {
        status(complete = true)
        val store = store()
        val first = store.cancel()
        store.updateUpload("u1") { it.copy(state = TransferState.Running, workId = "run-2", remoteFileId = "r2", partUrls = parts(1)) }
        store.markCancelled("u1")!!
        assertTrue(discardCancelledUpload(frameio.api, store, first) { _, _ -> fail("no longer the cancel's upload") })
        assertEquals(TransferState.Cancelled, store.upload("u1")!!.state)
    }

    // ---- Sending parts (UploadWorker) -------------------------------------------------------------

    /** Sends 10 parts, each taking a moment; [stopAfterFirst] stops the run as the first part lands. */
    private fun sendTen(parallel: Boolean, stopAfterFirst: (java.util.concurrent.atomic.AtomicBoolean) -> Unit): Pair<List<Int>, Int> {
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        val started = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val inFlight = java.util.concurrent.atomic.AtomicInteger()
        val most = java.util.concurrent.atomic.AtomicInteger()
        // Parallel: the first parts all get going before any of them lands.
        val allGoing = java.util.concurrent.CountDownLatch(if (parallel) MAX_PARTS_IN_FLIGHT else 1)
        try {
            runBlocking {
                sendParts((0 until 10).toList(), parallel, keepGoing = { !stop.get() }) { part ->
                    started += part
                    most.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                    allGoing.countDown()
                    allGoing.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    Thread.sleep(20)
                    inFlight.decrementAndGet()
                    stopAfterFirst(stop)
                }
            }
            fail("expected the send to stop")
        } catch (_: UploadStopped) {
        }
        return started.toList() to most.get()
    }

    @Test fun `once the upload is no longer the run's, no further part starts`() {
        // A cancel (markCancelled) lands while the first parts are on their way: WorkManager stops the
        // run only a moment later, but the parts waiting for their turn never start.
        val (started, most) = sendTen(parallel = true) { it.set(true) }
        assertEquals(MAX_PARTS_IN_FLIGHT, started.size)
        assertEquals(MAX_PARTS_IN_FLIGHT, most)
        val (one, _) = sendTen(parallel = false) { it.set(true) }
        assertEquals(listOf(0), one)
    }

    @Test fun `a part that can't be noted as the run's stops the whole send`() {
        // UploadWorker throws UploadStopped when noting an accepted part fails (cancelled meanwhile).
        // It no longer owns the upload by then, so it can't start another part either.
        val lost: (java.util.concurrent.atomic.AtomicBoolean) -> Unit = { it.set(true); throw UploadStopped() }
        val (started, _) = sendTen(parallel = true, lost)
        assertEquals(MAX_PARTS_IN_FLIGHT, started.size)
        val (one, _) = sendTen(parallel = false, lost)
        assertEquals(listOf(0), one)
    }

    @Test fun `parts all go when nothing stops the run, a few at a time`() = runBlocking {
        val sent = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        val inFlight = java.util.concurrent.atomic.AtomicInteger()
        val most = java.util.concurrent.atomic.AtomicInteger()
        sendParts((0 until 8).toList(), parallel = true, keepGoing = { true }) {
            most.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            Thread.sleep(10)
            inFlight.decrementAndGet()
            sent += it
        }
        assertEquals((0 until 8).toSet(), sent.toSet())
        assertTrue(most.get() <= MAX_PARTS_IN_FLIGHT)
    }

    // ---- A run stopping (UploadWorker's catch) ----------------------------------------------------

    @Test fun `a run stopped after noting the upload done leaves it done`() {
        // Stopped while finishing (stacking, folder lookup) after markDone: neither Queued (it would
        // be sent again, a duplicate) nor Failed.
        val store = store()
        assertTrue(store.markDone("u1", "r1") { it.ownedBy("run-1") })
        assertFalse(store.upload("u1")!!.workableBy("run-1"))
        assertFalse(store.noteStopped("u1", "run-1", TransferState.Queued))
        assertFalse(store.noteStopped("u1", "run-1", TransferState.Failed, "boom"))
        val u = store.upload("u1")!!
        assertEquals(TransferState.Done, u.state)
        assertEquals("r1", u.remoteFileId)
        assertNull(u.error)
    }

    @Test fun `a stopped run leaves a cancelled upload or a newer run's alone`() {
        val cancelled = store()
        cancelled.markCancelled("u1")!!
        assertFalse(cancelled.noteStopped("u1", "run-1", TransferState.Queued))
        assertEquals(TransferState.Cancelled, cancelled.upload("u1")!!.state)
        // Even an upload saved before runs were noted (no workId) stays cancelled.
        val legacy = store(upload(state = TransferState.Cancelled))
        assertFalse(legacy.noteStopped("u1", "run-1", TransferState.Queued))
        val retried = store(upload(state = TransferState.Running).copy(workId = "run-2"))
        assertFalse(retried.noteStopped("u1", "run-1", TransferState.Failed, "boom"))
        assertEquals(TransferState.Running, retried.upload("u1")!!.state)
    }

    @Test fun `a stopped run that still owns the upload queues it again or fails it`() {
        val store = store()
        assertTrue(store.noteStopped("u1", "run-1", TransferState.Queued))
        assertEquals(TransferState.Queued, store.upload("u1")!!.state)
        assertTrue(store.noteStopped("u1", "run-1", TransferState.Failed, "boom"))
        assertEquals("boom", store.upload("u1")!!.error)
    }

    // ---- Queueing (TransferManager.enqueueUpload) -------------------------------------------------

    @Test fun `queueing hands the upload to the new request`() {
        val store = store(upload(state = TransferState.Failed).copy(workId = "run-1", error = "boom"))
        val pending = store.markQueued("u1", retryableUpload)!!
        val u = store.upload("u1")!!
        assertEquals(TransferState.Queued, u.state)
        assertNull(u.error)
        assertFalse(u.ownedBy("run-1"))
        assertTrue(store.claimQueued("u1", pending, "run-2"))
        assertTrue(store.upload("u1")!!.ownedBy("run-2"))
    }

    @Test fun `a cancel while the request is built is not overwritten`() {
        val store = store(upload(state = TransferState.Failed))
        val pending = store.markQueued("u1", retryableUpload)!!
        val c = store.markCancelled("u1")!!
        assertFalse(store.claimQueued("u1", pending, "run-2"))
        val u = store.upload("u1")!!
        assertEquals(TransferState.Cancelled, u.state)
        assertEquals(c.token, u.workId)
    }

    @Test fun `only the latest queueing starts a run`() {
        // Cancel, Retry, Cancel, Retry in quick succession: only the last request is handed the upload.
        val store = store(upload(state = TransferState.Failed))
        val first = store.markQueued("u1", retryableUpload)!!
        store.markCancelled("u1")!!
        val second = store.markQueued("u1", retryableUpload)!!
        assertFalse(store.claimQueued("u1", first, "run-a"))
        assertTrue(store.claimQueued("u1", second, "run-b"))
        assertTrue(store.upload("u1")!!.ownedBy("run-b"))
    }

    // ---- Sign-out during a cancel's grace period --------------------------------------------------

    @Test fun `a cancel's removal after a sign-out deletes nothing`() = runBlocking {
        status(complete = false)
        frameio.on(delete, "", code = 204)
        val store = store()
        val c = store.cancel()
        discardCancelledUpload(frameio.api, store, c, mayDelete = { false }) { _, _ -> fail("not complete") }
        assertFalse(status in frameio.calls)
        assertFalse(deleted())
    }

    @Test fun `a sign-out while Frame io is being asked deletes nothing`() = runBlocking {
        status(complete = false)
        frameio.on(delete, "", code = 204)
        val store = store()
        val c = store.cancel()
        var signedIn = true
        frameio.duringCall = { route -> if (route == status) signedIn = false }
        discardCancelledUpload(frameio.api, store, c, mayDelete = { signedIn }) { _, _ -> fail("not complete") }
        assertTrue(status in frameio.calls)
        assertFalse(deleted())
    }

    // ---- Queueing never undoes a done upload, done only once ---------------------------------------

    @Test fun `queueing never turns a done upload back into a new one`() {
        // A cancel's late check found the file complete and noted it done just as Retry was tapped:
        // queueing it again would create the file a second time (a duplicate).
        val store = store()
        val d = store.cancel()
        assertTrue(store.markDone("u1", "r1") { it.workId == d.token })
        assertNull(store.markQueued("u1", retryableUpload))
        assertNull(store.markQueued("u1") { true })
        val u = store.upload("u1")!!
        assertEquals(TransferState.Done, u.state)
        assertEquals("r1", u.remoteFileId)
        assertEquals(d.token, u.workId)
    }

    @Test fun `each way of queueing only takes the upload it expects`() {
        // A new upload cancelled before it was queued (e.g. while its shared file was copied) stays cancelled...
        val fresh = store(upload(state = TransferState.Queued, remote = null).copy(partUrls = null))
        assertTrue(fresh.upload("u1")!!.let(freshUpload))
        fresh.markCancelled("u1")!!
        assertNull(fresh.markQueued("u1", freshUpload))
        assertEquals(TransferState.Cancelled, fresh.upload("u1")!!.state)
        // ...until the user retries it.
        assertNotNull(fresh.markQueued("u1", retryableUpload))
        // One under way can't be retried into a second run.
        val running = store()
        assertNull(running.markQueued("u1", retryableUpload))
        assertNull(running.markQueued("u1", freshUpload))
        assertTrue(running.upload("u1")!!.ownedBy("run-1"))
    }

    @Test fun `an upload is noted done once only`() {
        // The worker finishing and a cancel's late check both find the file complete: what follows an
        // upload (watching it, stacking it) runs for one of them only.
        val store = store()
        assertTrue(store.markDone("u1", "r1") { true })
        assertFalse(store.markDone("u1", "r1") { true })
    }

    // ---- Attempts of the same request -------------------------------------------------------------

    @Test fun `an earlier attempt still finishing a part writes nothing into a later one`() {
        val store = store(upload(state = TransferState.Queued).copy(workId = "req", partUrls = parts(2)))
        val first = uploadRunId("req", 0)
        val second = uploadRunId("req", 1)
        assertNotNull(store.adoptRun("u1", "req", 0))
        assertTrue(store.notePart("u1", first, "r1", 0, 10))
        // WorkManager runs the request again: the second attempt takes over and starts a new file.
        assertNotNull(store.adoptRun("u1", "req", 1))
        store.updateUpload("u1") { it.copy(remoteFileId = "r2", partUrls = parts(2), doneParts = emptyList()) }
        // The first attempt's last part lands now (WorkManager stopped it, its call went on).
        assertFalse(store.notePart("u1", first, "r1", 1, 20))
        assertFalse(store.noteStopped("u1", first, TransferState.Failed, "boom"))
        // A part of another file is never noted on this one, whoever sends it.
        assertFalse(store.notePart("u1", second, "r1", 1, 20))
        assertTrue(store.notePart("u1", second, "r2", 0, 10))
        val u = store.upload("u1")!!
        assertEquals(listOf(0), u.doneParts)
        assertEquals("r2", u.remoteFileId)
        assertEquals(TransferState.Queued, u.state)
        assertNull(u.error)
    }

    @Test fun `a run only takes over its own request's upload`() {
        assertNull(store(upload().copy(workId = "other")).adoptRun("u1", "req", 0))
        assertNull(store(upload().copy(workId = PENDING_UPLOAD_WORK + "x")).adoptRun("u1", "req", 0))
        assertNull(store(upload(state = TransferState.Done).copy(workId = "req")).adoptRun("u1", "req", 0))
        val cancelled = store(upload(state = TransferState.Running).copy(workId = "req"))
        cancelled.markCancelled("u1")!!
        assertNull(cancelled.adoptRun("u1", "req", 1))
        // Saved before runs were noted: taken over.
        assertEquals(uploadRunId("req", 0), store(upload()).adoptRun("u1", "req", 0)!!.workId)
    }

    @Test fun `an earlier attempt getting there late never takes the upload back`() {
        val store = store(upload(state = TransferState.Queued).copy(workId = "req", partUrls = parts(2)))
        assertNotNull(store.adoptRun("u1", "req", 2))
        // Attempt 1 (stopped, then run again as 2) reaches adoptRun only now, or attempt 2 itself again.
        assertNull(store.adoptRun("u1", "req", 1))
        assertNull(store.adoptRun("u1", "req", 2))
        assertEquals(uploadRunId("req", 2), store.upload("u1")!!.workId)
        // A stopped attempt takes nothing, even a later one.
        assertNull(store.adoptRun("u1", "req", 3) { true })
        assertEquals(uploadRunId("req", 3), store.adoptRun("u1", "req", 3)!!.workId)
    }

    // ---- A failing part stops the others ----------------------------------------------------------

    @Test fun `a failing part stops the parts in flight beside it at once`() = runBlocking {
        val cancelled = java.util.concurrent.atomic.AtomicInteger()
        val entered = java.util.concurrent.atomic.AtomicInteger()
        val blocking = java.util.concurrent.CountDownLatch(MAX_PARTS_IN_FLIGHT - 1)
        // A slow part: its call ends only once it is cancelled.
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            blocking.countDown()
            val deadline = System.currentTimeMillis() + 10_000
            while (!chain.call().isCanceled() && System.currentTimeMillis() < deadline) Thread.sleep(5)
            if (chain.call().isCanceled()) cancelled.incrementAndGet()
            throw java.io.IOException("Canceled")
        }.build()
        val began = System.currentTimeMillis()
        try {
            sendParts((0 until 10).toList(), parallel = true, keepGoing = { true }) { part ->
                if (entered.incrementAndGet() == MAX_PARTS_IN_FLIGHT) {
                    blocking.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    throw java.io.IOException("part failed")
                }
                val body = ByteArray(0).toRequestBody()
                client.newCall(okhttp3.Request.Builder().url("https://s3.invalid/p$part").put(body).build()).executeCancellable().close()
            }
            fail("expected the failed part to surface")
        } catch (e: java.io.IOException) {
            assertEquals("part failed", e.message)
        }
        assertEquals(MAX_PARTS_IN_FLIGHT - 1, cancelled.get())
        // No other part started, and the ones in flight didn't run to their end.
        assertEquals(MAX_PARTS_IN_FLIGHT, entered.get())
        assertTrue(System.currentTimeMillis() - began < 5_000)
    }

    // ---- A cancel's check: saved, and bound to the session ----------------------------------------

    private fun <T : Any> waitFor(what: () -> T?): T {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            what()?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("timed out")
    }

    @Test fun `a cancel's check survives the app being killed, and a sign-out forgets it`() {
        val dir = app.filesDir.resolve("remote-upload-test-persist").apply { deleteRecursively() }
        val store = TransferStore(dir)
        store.addUpload(upload(state = TransferState.Running).copy(workId = "run-1"))
        val d = store.cancel()
        // The app is killed: the next start reads it back (TransferManager.reconcileUploads schedules it again).
        val reopened = waitFor { TransferStore(dir).takeIf { it.pendingDiscard(d.token) != null } }
        assertEquals(d, reopened.pendingDiscard(d.token))
        reopened.clearAll()
        assertTrue(waitFor { TransferStore(dir).pendingDiscards().isEmpty().takeIf { it } })
    }

    @Test fun `a sign-out is saved before it returns`() {
        val dir = app.filesDir.resolve("remote-upload-test-sync-clear").apply { deleteRecursively() }
        val store = TransferStore(dir)
        store.addUpload(upload(state = TransferState.Running).copy(workId = "run-1"))
        val d = store.cancel()
        waitFor { TransferStore(dir).takeIf { it.pendingDiscard(d.token) != null } }
        store.addUpload(upload(state = TransferState.Running).copy(id = "u2", workId = "run-2"))
        store.markCancelled("u2")!!.discard()!!.let { assertTrue(store.addDiscard(it)) }
        store.clearAll()
        // The app killed right after (the end of the session is noted once clearAll returns): nothing comes back.
        val reopened = TransferStore(dir)
        assertTrue(reopened.pendingDiscards().isEmpty())
        assertTrue(reopened.uploads.value.isEmpty())
        // Nor later, from a save queued before.
        Thread.sleep(200)
        assertTrue(TransferStore(dir).pendingDiscards().isEmpty())
        assertTrue(TransferStore(dir).uploads.value.isEmpty())
    }

    @Test fun `a cancel landing during a sign-out leaves nothing for the next session`() = runBlocking {
        status(complete = false)
        frameio.on(delete, "", code = 204)
        // Marked cancelled before the sign-out cleared the store, its check saved only after: refused.
        val late = store()
        val d = late.markCancelled("u1")!!.discard()!!
        late.clearAll()
        assertFalse(late.addDiscard(d))
        assertNull(late.pendingDiscard(d.token))
        assertTrue(discardCancelledUpload(frameio.api, late, d) { _, _ -> fail("signed out") })
        // Saved just before: cleared with the uploads, so its check, however late, does nothing.
        val early = store()
        val e = early.cancel()
        early.clearAll()
        assertTrue(discardCancelledUpload(frameio.api, early, e) { _, _ -> fail("signed out") })
        assertFalse(status in frameio.calls)
        assertFalse(deleted())
    }

    @Test fun `a sign-out clearing the store while a cancel's check asks Frame io deletes nothing`() = runBlocking {
        status(complete = false)
        frameio.on(delete, "", code = 204)
        val store = store()
        val d = store.cancel()
        frameio.duringCall = { route -> if (route == status) store.clearAll() }
        assertTrue(discardCancelledUpload(frameio.api, store, d) { _, _ -> fail("signed out") })
        assertTrue(status in frameio.calls)
        assertFalse(deleted())
    }

    // ---- A cancelled call's answer is closed ------------------------------------------------------

    @Test fun `an answer arriving as the call is cancelled is closed`() = runBlocking {
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        val job = kotlinx.coroutines.Job()
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            // The cancel lands as the answer comes back: too late to stop the call itself.
            job.cancel()
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(object : okhttp3.ResponseBody() {
                    override fun contentType(): okhttp3.MediaType? = null
                    override fun contentLength() = 0L
                    override fun source(): okio.BufferedSource = okio.Buffer()
                    override fun close() = closed.set(true)
                }).build()
        }.build()
        // One thread: the call can only be cancelled once execute() has returned.
        val single = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            kotlinx.coroutines.withContext(job + single.asCoroutineDispatcher()) {
                client.newCall(okhttp3.Request.Builder().url("https://s3.invalid/p").build()).executeCancellable()
            }
            fail("expected the cancel to surface")
        } catch (_: kotlinx.coroutines.CancellationException) {
        } finally {
            single.shutdown()
        }
        assertTrue(closed.get())
    }

    // ---- A DELETE right after creating a file (UploadWorker) is bound to the session --------------

    private fun manager(): TransferManager {
        // signOut cancels work by tag: WorkManager must be there (once per test process).
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        val transfers = TransferStore(app.filesDir.resolve("remote-upload-test-${stores++}").apply { deleteRecursively() })
        return TransferManager(app, transfers, dev.finalish.core.data.SettingsStore(app, testScope), testScope)
    }

    @Test fun `a sign-out stops a delete in flight and waits for it, and none starts after`() = runBlocking {
        val tm = manager()
        val session = tm.session()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val stopped = java.util.concurrent.atomic.AtomicBoolean()
        val caller = launch(kotlinx.coroutines.Dispatchers.Default) {
            tm.inSession(session) {
                started.complete(Unit)
                try {
                    // Bounded, so a failing check below can't hang the test.
                    kotlinx.coroutines.delay(10_000)
                } finally {
                    stopped.set(true)
                }
            }
        }
        started.await()
        // The worker that asked for it is stopped (the cancel): the delete goes on.
        caller.cancel()
        kotlinx.coroutines.delay(50)
        assertFalse(stopped.get())
        tm.signOut()
        assertTrue(stopped.get())
        caller.join()
        val ran = java.util.concurrent.atomic.AtomicBoolean()
        tm.inSession(session) { ran.set(true) }
        assertFalse(ran.get())
    }

    // ---- Follow-ups of #67 (issue #71) -------------------------------------------------------------

    @Test fun `a discard is never saved ahead of the cancel that made it`() {
        val dir = app.filesDir.resolve("remote-upload-test-save-order").apply { deleteRecursively() }
        val store = TransferStore(dir)
        store.addUpload(upload(state = TransferState.Running).copy(workId = "run-1"))
        store.addUpload(upload(state = TransferState.Running, remote = "r2").copy(id = "u2", workId = "run-2"))
        waitFor { TransferStore(dir).takeIf { it.uploads.value.size == 2 } }
        val uploadsFile = dir.resolve("uploads.json")
        val blocked = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val problems = java.util.concurrent.CopyOnWriteArrayList<String>()
        val seen = java.util.concurrent.atomic.AtomicInteger()
        var first = true
        store.onSaved = { file ->
            if (file == uploadsFile && first) {
                // The first cancel's save is being written when the second cancel lands.
                first = false
                blocked.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
            if (file.name == "pending_discards.json") {
                // What the app would read back if killed right now: every saved discard's cancel too.
                val disk = TransferStore(dir)
                disk.pendingDiscards().forEach { d ->
                    if (disk.upload(d.uploadId)?.workId != d.token) problems += "${d.uploadId}'s discard saved before its cancel"
                }
                seen.set(disk.pendingDiscards().size)
            }
        }
        store.cancel("u1")
        assertTrue(blocked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        // "Cancel all": the next cancel, while the first one's save is written.
        store.cancel("u2")
        release.countDown()
        waitFor { seen.get().takeIf { it == 2 } }
        assertEquals(emptyList<String>(), problems.toList())
    }

    @Test fun `a discard whose file is back in use is settled without asking Frame io`() = runBlocking {
        status(complete = false)
        frameio.on(delete, "", code = 204)
        val store = store()
        val d = store.cancel()
        // Killed before the cancel was saved: the upload came back, queued to resume into r1.
        store.updateUpload("u1") { upload(state = TransferState.Queued).copy(workId = "run-2") }
        assertTrue(discardCancelledUpload(frameio.api, store, d) { _, _ -> fail("not complete") })
        assertFalse(status in frameio.calls)
        assertFalse(deleted())
    }

    @Test fun `a sign-out stops a stale file's check and waits for it, and a worker stop stops it too`() = runBlocking {
        val tm = manager()
        suspend fun check(stopped: java.util.concurrent.atomic.AtomicBoolean): kotlinx.coroutines.Job {
            val started = kotlinx.coroutines.CompletableDeferred<Unit>()
            val job = launch(kotlinx.coroutines.Dispatchers.Default) {
                tm.sessionWork {
                    started.complete(Unit)
                    try {
                        // Bounded, so a failing check below can't hang the test.
                        kotlinx.coroutines.delay(10_000)
                    } finally {
                        stopped.set(true)
                    }
                }
            }
            started.await()
            return job
        }
        // The worker is stopped (WorkManager): the check stops with it.
        val byWorker = java.util.concurrent.atomic.AtomicBoolean()
        check(byWorker).let { it.cancel(); it.join() }
        assertTrue(byWorker.get())
        // A sign-out: stopped, and over by the time signOut returns.
        val bySignOut = java.util.concurrent.atomic.AtomicBoolean()
        val worker = check(bySignOut)
        tm.signOut()
        assertTrue(bySignOut.get())
        worker.join()
    }

    @Test fun `a sign-out clears the store even when stopping the work fails`() = runBlocking {
        val transfers = TransferStore(app.filesDir.resolve("remote-upload-test-${stores++}").apply { deleteRecursively() })
        transfers.addUpload(upload(state = TransferState.Running).copy(workId = "run-1"))
        val d = transfers.cancel()
        val settings = dev.finalish.core.data.SettingsStore(app, testScope)
        val tm = TransferManager(app, transfers, settings, testScope) { throw IllegalStateException("WorkManager unavailable") }
        try {
            tm.signOut()
            fail("expected the failure to surface, so the cleanup runs again")
        } catch (_: IllegalStateException) {
        }
        assertTrue(transfers.uploads.value.isEmpty())
        assertNull(transfers.pendingDiscard(d.token))
        assertTrue(TransferStore(transfers.offlineDir.parentFile!!).pendingDiscards().isEmpty())
    }
}
