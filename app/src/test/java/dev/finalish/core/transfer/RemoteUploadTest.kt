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

    private fun store(item: UploadItem = upload(state = TransferState.Running).copy(workId = "run-1")): TransferStore {
        val store = TransferStore(app.filesDir.resolve("remote-upload-test").apply { deleteRecursively() })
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

    @Test fun `few missing parts may still complete the file, many cannot`() {
        val few = store(upload(state = TransferState.Running).copy(partUrls = parts(10), doneParts = (0 until 7).toList()))
        assertTrue(few.markCancelled("u1")!!.mayComplete)
        val many = store(upload(state = TransferState.Running).copy(partUrls = parts(10), doneParts = (0 until 6).toList()))
        assertFalse(many.markCancelled("u1")!!.mayComplete)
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
}
