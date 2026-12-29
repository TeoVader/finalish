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

    @Test fun originalOfflineQualityDownloadsSourceFileWithOriginalExtension() {
        val proRes = Asset(
            "v1", name = "Master_Cut.mov", mediaType = "video/quicktime",
            mediaLinks = MediaLinks(
                original = MediaLink(downloadUrl = "https://example.com/master.mov"),
                highQuality = MediaLink(downloadUrl = "https://example.com/proxy_1080.mp4"),
            ),
        )
        assertEquals(
            OfflineDownloadTarget("https://example.com/proxy_1080.mp4", "mp4"),
            offlineDownloadTarget(proRes, dev.finalish.core.data.OfflineQuality.Standard),
        )
        assertEquals(
            OfflineDownloadTarget("https://example.com/master.mov", "mov"),
            offlineDownloadTarget(proRes, dev.finalish.core.data.OfflineQuality.Original),
        )

        val wav = Asset(
            "a1", name = "Stem.wav", mediaType = "audio/wav",
            mediaLinks = MediaLinks(
                original = MediaLink(downloadUrl = "https://example.com/stem.wav"),
                highQuality = MediaLink(downloadUrl = "https://example.com/stem.m4a"),
            ),
        )
        assertEquals(
            OfflineDownloadTarget("https://example.com/stem.wav", "wav"),
            offlineDownloadTarget(wav, dev.finalish.core.data.OfflineQuality.Original),
        )

        // Downloads disabled (no original.downloadUrl) still returns null even with Original quality.
        val restricted = proRes.copy(mediaLinks = MediaLinks(
            original = playback,
            highQuality = MediaLink(downloadUrl = "https://example.com/proxy_1080.mp4"),
        ))
        assertNull(offlineDownloadTarget(restricted, dev.finalish.core.data.OfflineQuality.Original))
    }
}
