package dev.finalish.core.transfer

import dev.finalish.core.model.Asset
import dev.finalish.core.model.MediaLink
import dev.finalish.core.model.MediaLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfflineDownloadUrlTest {
    private val playback = MediaLink(url = "https://example.com/play", inlineUrl = "https://example.com/inline")

    @Test fun playbackAndRenditionDownloadsDoNotGrantPermission() {
        listOf("video/mp4", "image/jpeg", "audio/mpeg", "application/pdf").forEach { type ->
            val file = Asset("file", mediaType = type, mediaLinks = MediaLinks(
                original = playback, highQuality = playback.copy(downloadUrl = "https://example.com/rendition"),
            ))
            assertNull(offlineDownloadUrl(file))
        }
    }

    @Test fun allowedVideoUsesDownloadRenditionAndFallsBackToOriginal() {
        val file = Asset("file", mediaType = "video/mp4", mediaLinks = MediaLinks(
            original = MediaLink(downloadUrl = "https://example.com/original"), highQuality = playback,
        ))
        assertEquals("https://example.com/original", offlineDownloadUrl(file))
        assertEquals("https://example.com/rendition", offlineDownloadUrl(file.copy(mediaLinks = file.mediaLinks!!.copy(
            highQuality = playback.copy(downloadUrl = "https://example.com/rendition"),
        ))))
    }

    @Test fun transcodedAudioUsesM4aExtensionWhileOriginalKeepsSourceExtension() {
        val wavWithAac = Asset(
            "a1", name = "Master.wav", mediaType = "audio/wav",
            mediaLinks = MediaLinks(
                original = MediaLink(downloadUrl = "https://example.com/master.wav"),
                highQuality = MediaLink(downloadUrl = "https://example.com/master.m4a"),
            ),
        )
        assertEquals(OfflineDownloadTarget("https://example.com/master.m4a", "m4a"), offlineDownloadTarget(wavWithAac))

        val flacWithEfficient = Asset(
            "a2", name = "Mix.flac", mediaType = "audio/flac",
            mediaLinks = MediaLinks(
                original = MediaLink(downloadUrl = "https://example.com/mix.flac"),
                efficient = MediaLink(downloadUrl = "https://example.com/mix.m4a"),
            ),
        )
        assertEquals(OfflineDownloadTarget("https://example.com/mix.m4a", "m4a"), offlineDownloadTarget(flacWithEfficient))

        val wavOriginalOnly = wavWithAac.copy(mediaLinks = MediaLinks(original = MediaLink(downloadUrl = "https://example.com/master.wav")))
        assertEquals(OfflineDownloadTarget("https://example.com/master.wav", "wav"), offlineDownloadTarget(wavOriginalOnly))
    }
}
