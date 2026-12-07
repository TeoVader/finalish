package dev.finalish.core.transfer

import android.app.PendingIntent
import android.content.ComponentName
import dev.finalish.core.notify.NotificationActionReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The upload notification's Cancel goes through TransferManager.cancelUpload (issue #70): the
 * upload shows as cancelled and its half-made file is checked, instead of WorkManager only
 * stopping the run and the upload resuming on the next start.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class UploadNotificationTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun up(id: String) = UploadItem(
        id = id, accountId = "acc", folderId = "f1", uri = "file:///$id.mov", name = "$id.mov",
        mimeType = "video/quicktime", totalBytes = 100, state = TransferState.Running,
    )

    /** The notification's Cancel action, as the receiver gets it. */
    private fun cancelOf(info: androidx.work.ForegroundInfo): Pair<PendingIntent, android.content.Intent> {
        val pi = info.notification.actions.single().actionIntent
        val shadow = shadowOf(pi)
        assertTrue(shadow.isBroadcast)
        // Immutable, like every other PendingIntent of the app; the receiver is not exported.
        assertNotEquals(0, shadow.flags and PendingIntent.FLAG_IMMUTABLE)
        return pi to shadow.savedIntent
    }

    @Test fun `a single upload's Cancel cancels that upload, not only its run`() {
        val (_, intent) = cancelOf(TransferNotifications.foreground(app, 1, "u1.mov", 0.4f, uploadId = "u1"))
        assertEquals(ComponentName(app, NotificationActionReceiver::class.java), intent.component)
        assertEquals(NotificationActionReceiver.CANCEL_UPLOAD, intent.action)
        assertEquals("u1", intent.getStringExtra(NotificationActionReceiver.EXTRA_UPLOAD))
    }

    @Test fun `each upload gets its own Cancel, so a stale tap cancels the upload it was shown for`() {
        val (first, _) = cancelOf(TransferNotifications.foreground(app, 1, "u1.mov", 0.9f, uploadId = "u1"))
        val (second, _) = cancelOf(TransferNotifications.foreground(app, 1, "u2.mov", 0.1f, uploadId = "u2"))
        assertNotEquals(first, second)
        assertEquals("u1", shadowOf(first).savedIntent.getStringExtra(NotificationActionReceiver.EXTRA_UPLOAD))
    }

    @Test fun `the upload notification cancels its only upload, or all of them`() {
        val store = TransferStore(app.filesDir.resolve("upload-notification-test").apply { deleteRecursively() })
        store.addUpload(up("u1"))
        UploadBatch.join("u1", store)
        val (_, one) = cancelOf(UploadBatch.notification(app, store))
        assertEquals(NotificationActionReceiver.CANCEL_UPLOAD, one.action)
        assertEquals("u1", one.getStringExtra(NotificationActionReceiver.EXTRA_UPLOAD))

        store.addUpload(up("u2"))
        UploadBatch.join("u2", store)
        val (_, all) = cancelOf(UploadBatch.notification(app, store))
        assertEquals(NotificationActionReceiver.CANCEL_UPLOADS, all.action)
    }
}
