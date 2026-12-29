package dev.finalish.ui.home

import dev.finalish.core.model.MediaKind
import dev.finalish.core.transfer.DeviceDownload
import dev.finalish.core.transfer.DownloadItem
import dev.finalish.core.transfer.TransferState
import dev.finalish.core.transfer.UploadItem
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeBadgeTest {
    @Test fun `activeTransferCount includes running and queued device downloads`() {
        val uploads = listOf(
            UploadItem("u1", "a", "f", "F", "content://1", "a.mp4", "video/mp4", 10, state = TransferState.Running),
            UploadItem("u2", "a", "f", "F", "content://2", "b.mp4", "video/mp4", 10, state = TransferState.Done),
        )
        val offline = listOf(
            DownloadItem("d1", "a", "p", "c.mp4", MediaKind.Video, state = TransferState.Queued),
            DownloadItem("d2", "a", "p", "d.mp4", MediaKind.Video, state = TransferState.Failed),
        )
        val device = listOf(
            DeviceDownload("dd1", "a", "e.mov", folder = false, path = "Finalish/e.mov", state = TransferState.Running),
            DeviceDownload("dd2", "a", "Day1", folder = true, path = "Finalish/Day1", state = TransferState.Queued),
            DeviceDownload("dd3", "a", "f.mov", folder = false, path = "Finalish/f.mov", state = TransferState.Done),
            DeviceDownload("dd4", "a", "g.mov", folder = false, path = "Finalish/g.mov", state = TransferState.Cancelled),
        )
        assertEquals(4, activeTransferCount(uploads, offline, device))
        assertEquals(2, activeTransferCount(emptyList(), emptyList(), device))
    }
}
