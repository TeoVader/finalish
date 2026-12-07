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

    // ---- Cancelling (TransferManager.cancelUpload) ------------------------------------------------

    private fun cancelled(): TransferStore {
        val store = TransferStore(app.filesDir.resolve("remote-upload-test").apply { deleteRecursively() })
        // As cancelUpload leaves it: cancelled, and the remote file forgotten.
        store.addUpload(upload(state = TransferState.Cancelled, remote = null).copy(partUrls = null, partsCreatedAt = null))
        return store
    }

    @Test fun `cancelling deletes the half-made file`() = runBlocking {
        status(complete = false)
        frameio.on(delete, "", code = 204)
        val store = cancelled()
        discardCancelledUpload(frameio.api, store, "u1", "acc", "r1")
        assertTrue(deleted())
        assertEquals(TransferState.Cancelled, store.upload("u1")!!.state)
    }

    @Test fun `cancelling after every part went through keeps the file and shows it done`() = runBlocking {
        status(complete = true)
        val store = cancelled()
        discardCancelledUpload(frameio.api, store, "u1", "acc", "r1")
        assertFalse(deleted())
        val u = store.upload("u1")!!
        assertEquals(TransferState.Done, u.state)
        assertEquals("r1", u.remoteFileId)
        assertEquals(100L, u.doneBytes)
    }

    @Test fun `cancelling offline leaves the file alone`() = runBlocking {
        frameio.on(status, """{"errors":[{"detail":"Unavailable"}]}""", code = 503)
        val store = cancelled()
        discardCancelledUpload(frameio.api, store, "u1", "acc", "r1")
        assertFalse(deleted())
        assertEquals(TransferState.Cancelled, store.upload("u1")!!.state)
    }

    @Test fun `a complete file does not override a retry started meanwhile`() = runBlocking {
        status(complete = true)
        val store = cancelled()
        store.updateUpload("u1") { it.copy(state = TransferState.Queued) }
        discardCancelledUpload(frameio.api, store, "u1", "acc", "r1")
        assertEquals(TransferState.Queued, store.upload("u1")!!.state)
        assertNull(store.upload("u1")!!.remoteFileId)
    }
}
