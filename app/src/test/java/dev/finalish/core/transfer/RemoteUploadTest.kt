package dev.finalish.core.transfer

import dev.finalish.core.model.UploadUrl
import dev.finalish.testing.FakeFrameio.Companion.data
import dev.finalish.testing.ViewModelTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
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
        assertEquals("r1", frameio.api.completedStaleFile(rejected, now = System.currentTimeMillis()))
        assertFalse(deleted())
    }

    @Test fun `a rejected part whose file is incomplete starts over`() = runBlocking {
        status(complete = false)
        frameio.on(delete, "", code = 204)
        assertNull(frameio.api.completedStaleFile(upload(partsCreatedAt = 0L), now = System.currentTimeMillis()))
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
        discardCancelledUpload(frameio.api, store, store.markCancelled("u1")!!)
        assertTrue(deleted())
        assertEquals(TransferState.Cancelled, store.upload("u1")!!.state)
    }

    @Test fun `cancelling after every part went through keeps the file and shows it done`() = runBlocking {
        status(complete = true)
        val store = store(upload(state = TransferState.Running).copy(error = "earlier"))
        var completed = false
        discardCancelledUpload(frameio.api, store, store.markCancelled("u1")!!) { markDone -> completed = markDone() }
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
        val c = store.markCancelled("u1")!!
        for (code in listOf(401, 403, 429, 503)) {
            frameio.on(status, """{"errors":[{"detail":"No"}]}""", code = code)
            discardCancelledUpload(frameio.api, store, c) { fail("not complete") }
        }
        frameio.on(status, data("""{"id":"r1"}"""))
        discardCancelledUpload(frameio.api, store, c) { fail("not complete") }
        frameio.offline(status)
        discardCancelledUpload(frameio.api, store, c) { fail("not complete") }
        assertFalse(deleted())
        assertEquals(TransferState.Cancelled, store.upload("u1")!!.state)
    }

    @Test fun `a complete file does not override a retry started meanwhile`() = runBlocking {
        status(complete = true)
        val store = store()
        val c = store.markCancelled("u1")!!
        // Retry: TransferManager.enqueueUpload hands it to a new run.
        store.updateUpload("u1") { it.copy(state = TransferState.Queued, workId = "run-2") }
        var completed = true
        discardCancelledUpload(frameio.api, store, c) { markDone -> completed = markDone() }
        assertFalse(completed)
        assertEquals(TransferState.Queued, store.upload("u1")!!.state)
        assertNull(store.upload("u1")!!.remoteFileId)
    }

    @Test fun `a complete file does not override a second cancel`() = runBlocking {
        status(complete = true)
        val store = store()
        val first = store.markCancelled("u1")!!
        store.updateUpload("u1") { it.copy(state = TransferState.Running, workId = "run-2", remoteFileId = "r2", partUrls = parts(1)) }
        store.markCancelled("u1")!!
        var completed = true
        discardCancelledUpload(frameio.api, store, first) { markDone -> completed = markDone() }
        assertFalse(completed)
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
        val pending = store.markQueued("u1")
        val u = store.upload("u1")!!
        assertEquals(TransferState.Queued, u.state)
        assertNull(u.error)
        assertFalse(u.ownedBy("run-1"))
        assertTrue(store.claimQueued("u1", pending, "run-2"))
        assertTrue(store.upload("u1")!!.ownedBy("run-2"))
    }

    @Test fun `a cancel while the request is built is not overwritten`() {
        val store = store(upload(state = TransferState.Failed))
        val pending = store.markQueued("u1")
        val c = store.markCancelled("u1")!!
        assertFalse(store.claimQueued("u1", pending, "run-2"))
        val u = store.upload("u1")!!
        assertEquals(TransferState.Cancelled, u.state)
        assertEquals(c.token, u.workId)
    }

    @Test fun `only the latest queueing starts a run`() {
        // Cancel, Retry, Cancel, Retry in quick succession: only the last request is handed the upload.
        val store = store(upload(state = TransferState.Failed))
        val first = store.markQueued("u1")
        store.markCancelled("u1")!!
        val second = store.markQueued("u1")
        assertFalse(store.claimQueued("u1", first, "run-a"))
        assertTrue(store.claimQueued("u1", second, "run-b"))
        assertTrue(store.upload("u1")!!.ownedBy("run-b"))
    }

    // ---- Sign-out during a cancel's grace period --------------------------------------------------

    @Test fun `a cancel's removal after a sign-out deletes nothing`() = runBlocking {
        status(complete = false)
        frameio.on(delete, "", code = 204)
        val store = store()
        val c = store.markCancelled("u1")!!
        discardCancelledUpload(frameio.api, store, c, mayDelete = { false }) { fail("not complete") }
        assertFalse(status in frameio.calls)
        assertFalse(deleted())
    }

    @Test fun `a sign-out while Frame io is being asked deletes nothing`() = runBlocking {
        status(complete = false)
        frameio.on(delete, "", code = 204)
        val store = store()
        val c = store.markCancelled("u1")!!
        var signedIn = true
        frameio.duringCall = { route -> if (route == status) signedIn = false }
        discardCancelledUpload(frameio.api, store, c, mayDelete = { signedIn }) { fail("not complete") }
        assertTrue(status in frameio.calls)
        assertFalse(deleted())
    }
}
