package dev.finalish.ui.viewer

import dev.finalish.core.data.PlaybackQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RenditionTest {
    @Test fun heightFromEncodeName() {
        assertEquals(1080, Rendition.heightFromUrl("https://assets.frame.io/encode/abc/h264_1080_best.mp4?Signature=x"))
        assertEquals(360, Rendition.heightFromUrl("https://assets.frame.io/encode/abc/h264_360.mp4"))
        assertNull(Rendition.heightFromUrl("https://at.adobe.com/dCEzido0ubMRucs"))
    }

    @Test fun nominalHeightIgnoresAspect() {
        assertEquals(1080, Rendition.nominalHeight(1920, 1080))
        assertEquals(1080, Rendition.nominalHeight(1920, 804)) // scope
        assertEquals(1080, Rendition.nominalHeight(1998, 1080)) // DCI flat
        assertEquals(1080, Rendition.nominalHeight(1080, 1920)) // vertical
        assertEquals(2160, Rendition.nominalHeight(3840, 2160))
        assertEquals(360, Rendition.nominalHeight(640, 360))
        assertNull(Rendition.nominalHeight(0, 0))
    }

    @Test fun labelsAndQuality() {
        assertEquals("1080p (HD)", Rendition(RenditionSource.HighQuality, 1080).label)
        assertEquals("Original", Rendition(RenditionSource.Original, null).label)
        assertEquals(PlaybackQuality.P720, Rendition(RenditionSource.Efficient, 720).quality)
        assertEquals("1440p", PlaybackQuality.labelFor(1440))
    }

    @Test fun oldSettingsMigrate() {
        assertEquals(PlaybackQuality.P1080, PlaybackQuality.parse("High"))
        assertEquals(PlaybackQuality.P360, PlaybackQuality.parse("Efficient"))
        assertEquals(PlaybackQuality.P180, PlaybackQuality.parse("Lowest"))
        assertEquals(PlaybackQuality.Auto, PlaybackQuality.parse(null))
        assertEquals(PlaybackQuality.P540, PlaybackQuality.parse("P540"))
    }

    @Test fun ladderOrder() {
        val l = qualityLadder(
            listOf(
                Rendition(RenditionSource.H264180, 180),
                Rendition(RenditionSource.HighQuality, 1080),
                Rendition(RenditionSource.Original, null),
                Rendition(RenditionSource.Efficient, 360),
            ),
        )
        assertEquals(listOf("Original", "1080p (HD)", "360p", "180p"), l.map { it.label })
    }

    @Test fun kindFromFrameioFileType() {
        assertEquals(dev.finalish.core.model.MediaKind.Image, dev.finalish.core.model.MediaKind.ofFileType("Image"))
        assertEquals(dev.finalish.core.model.MediaKind.Pdf, dev.finalish.core.model.MediaKind.ofFileType("PDF"))
        assertEquals(null, dev.finalish.core.model.MediaKind.ofFileType("Text"))
        assertEquals(dev.finalish.core.model.MediaKind.Image, dev.finalish.core.model.MediaKind.of("application/postscript", "logo.ai"))
        assertEquals(dev.finalish.core.model.MediaKind.Audio, dev.finalish.core.model.MediaKind.of(null, "voice.wma"))
        assertEquals(dev.finalish.core.model.MediaKind.Video, dev.finalish.core.model.MediaKind.of(null, "clip.3gp"))
    }

    @Test fun audioPlaysTheOriginalOnlyWhenAndroidDecodesIt() {
        val links = dev.finalish.core.model.MediaLinks(
            original = dev.finalish.core.model.MediaLink(inlineUrl = "https://x/original"),
            highQuality = dev.finalish.core.model.MediaLink(url = "https://x/aac"),
        )
        fun audio(name: String) = dev.finalish.core.model.Asset(id = "a", name = name, mediaLinks = links)
        assertEquals("https://x/original", audioStreamUrl(audio("take.wav")))
        assertEquals("https://x/aac", audioStreamUrl(audio("take.wma")))
        assertEquals("https://x/aac", audioStreamUrl(audio("take.aiff")))
    }

    @Test fun codecAwareOriginalExcludesCinemaAndRawCodecs() {
        fun video(name: String, codec: String?, width: Double = 1920.0, height: Double = 1080.0): dev.finalish.core.model.Asset {
            val meta = buildList {
                if (codec != null) add(dev.finalish.core.model.MetadataField(name = "Video Codec", value = kotlinx.serialization.json.JsonPrimitive(codec)))
                add(dev.finalish.core.model.MetadataField(name = "Resolution - Width", value = kotlinx.serialization.json.JsonPrimitive(width)))
                add(dev.finalish.core.model.MetadataField(name = "Resolution - Height", value = kotlinx.serialization.json.JsonPrimitive(height)))
            }
            return dev.finalish.core.model.Asset(
                id = "v", name = name, mediaType = "video/quicktime", metadata = meta,
                mediaLinks = dev.finalish.core.model.MediaLinks(
                    original = dev.finalish.core.model.MediaLink(inlineUrl = "https://x/orig"),
                    highQuality = dev.finalish.core.model.MediaLink(url = "https://x/hq"),
                    efficient = dev.finalish.core.model.MediaLink(url = "https://x/eff"),
                ),
            )
        }

        // Hardware-supported codecs map to expected Android MIME types.
        assertEquals("video/avc", originalVideoMime(video("clip.mp4", "H.264")))
        assertEquals("video/avc", originalVideoMime(video("clip.mov", "AVC")))
        assertEquals("video/hevc", originalVideoMime(video("clip.mov", "HEVC")))
        assertEquals("video/x-vnd.on2.vp9", originalVideoMime(video("clip.webm", "VP9")))
        assertEquals("video/av01", originalVideoMime(video("clip.mp4", "AV1")))

        // Cinema / mezzanine / RAW formats are always rejected.
        assertNull(originalVideoMime(video("master.mov", "Apple ProRes 422 HQ")))
        assertNull(originalVideoMime(video("master.mov", "apch")))
        assertNull(originalVideoMime(video("master.mov", "DNxHR HQX")))
        assertNull(originalVideoMime(video("master.mov", "DNxHD")))
        assertNull(originalVideoMime(video("cam.braw", "BRAW")))
        assertNull(originalVideoMime(video("cam.r3d", "REDCODE")))
        assertNull(originalVideoMime(video("cam.ari", "ARRIRAW")))
        assertNull(originalVideoMime(video("vfx.exr", "EXR")))
        assertNull(originalVideoMime(video("unknown.mov", null)))

        // Hardware decoder capability check respects resolution.
        val supports1080pOnly: (String, Int, Int) -> Boolean = { mime, w, h -> mime == "video/avc" && w <= 1920 && h <= 1080 }
        assertEquals(true, isOriginalVideoHardwarePlayable(video("ok.mp4", "H.264", 1920.0, 1080.0), supports1080pOnly))
        assertEquals(false, isOriginalVideoHardwarePlayable(video("4k.mp4", "H.264", 3840.0, 2160.0), supports1080pOnly))
        assertEquals(false, isOriginalVideoHardwarePlayable(video("prores.mov", "ProRes 422", 1920.0, 1080.0), supports1080pOnly))
    }

    @Test fun fallbackChainStepsDownOriginalToHqToEfficientTo180() {
        val asset = dev.finalish.core.model.Asset(
            id = "v1", name = "clip.mp4", mediaType = "video/mp4",
            mediaLinks = dev.finalish.core.model.MediaLinks(
                original = dev.finalish.core.model.MediaLink(inlineUrl = "https://x/orig"),
                highQuality = dev.finalish.core.model.MediaLink(url = "https://x/hq"),
                efficient = dev.finalish.core.model.MediaLink(url = "https://x/eff"),
                video180 = dev.finalish.core.model.MediaLink(url = "https://x/180"),
            ),
        )
        assertEquals("https://x/hq", nextFallbackUrl(asset, "https://x/orig", originalPlayable = true))
        assertEquals("https://x/eff", nextFallbackUrl(asset, "https://x/hq", originalPlayable = true))
        assertEquals("https://x/180", nextFallbackUrl(asset, "https://x/eff", originalPlayable = true))
        assertNull(nextFallbackUrl(asset, "https://x/180", originalPlayable = true))
        // Unplayable ProRes original is never picked as a fallback when HQ fails.
        assertEquals("https://x/eff", nextFallbackUrl(asset, "https://x/hq", originalPlayable = false))
    }

    @Test fun autoNeverPicksOriginalOnMeteredCellularAndUnplayableProDetected() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val renditions = Renditions(okhttp3.OkHttpClient(), scope) { _, _, _ -> true }
        val h264 = dev.finalish.core.model.Asset(
            id = "v1", name = "clip.mp4", mediaType = "video/mp4",
            metadata = listOf(dev.finalish.core.model.MetadataField(name = "Video Codec", value = kotlinx.serialization.json.JsonPrimitive("H.264"))),
            mediaLinks = dev.finalish.core.model.MediaLinks(
                original = dev.finalish.core.model.MediaLink(inlineUrl = "https://x/orig.mp4"),
                highQuality = dev.finalish.core.model.MediaLink(url = "https://x/h264_1080.mp4"),
                efficient = dev.finalish.core.model.MediaLink(url = "https://x/h264_360.mp4"),
            ),
        )
        renditions.probe(h264)
        assertEquals(true, renditions.list.value.any { it.source == RenditionSource.Original })
        assertEquals("https://x/orig.mp4", renditions.pickStreamUrl(h264, PlaybackQuality.Original) { false })
        assertEquals("https://x/h264_360.mp4", renditions.pickStreamUrl(h264, PlaybackQuality.Auto) { true })
        // Even with no proxies, Auto on metered cellular must NOT pick Original.
        val noProxyH264 = h264.copy(mediaLinks = dev.finalish.core.model.MediaLinks(original = dev.finalish.core.model.MediaLink(inlineUrl = "https://x/orig.mp4")))
        assertNull(renditions.pickStreamUrl(noProxyH264, PlaybackQuality.Auto) { true })
        assertEquals("https://x/orig.mp4", renditions.pickStreamUrl(noProxyH264, PlaybackQuality.Auto) { false })

        // Un-transcoded ProRes only is detected as unplayable format.
        val proResOnly = dev.finalish.core.model.Asset(
            id = "v2", name = "raw.mov", mediaType = "video/quicktime",
            metadata = listOf(dev.finalish.core.model.MetadataField(name = "Video Codec", value = kotlinx.serialization.json.JsonPrimitive("ProRes 4444"))),
            mediaLinks = dev.finalish.core.model.MediaLinks(
                original = dev.finalish.core.model.MediaLink(downloadUrl = "https://x/raw.mov"),
            ),
        )
        assertEquals(true, isUnplayableProFormatOnly(proResOnly) { _, _, _ -> true })
        assertNull(renditions.pickStreamUrl(proResOnly, PlaybackQuality.Original) { false })
    }

    @Test fun originalWithUnknownCodecIsTriedOnlyAsTheLastResort() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        fun renditions() = Renditions(okhttp3.OkHttpClient(), scope) { _, _, _ -> false }
        fun video(name: String = "clip.mp4", status: String? = "transcoded", codec: String? = null) = dev.finalish.core.model.Asset(
            id = "v", name = name, mediaType = "video/mp4", status = status,
            metadata = listOfNotNull(codec?.let { dev.finalish.core.model.MetadataField(name = "Video Codec", value = kotlinx.serialization.json.JsonPrimitive(it)) }),
            mediaLinks = dev.finalish.core.model.MediaLinks(original = dev.finalish.core.model.MediaLink(inlineUrl = "https://x/orig")),
        )
        val wifi = { false }
        // No codec in the metadata, or one this device has no hardware decoder for: try it, as 0.2.5 did.
        assertEquals("https://x/orig", renditions().pickStreamUrl(video(), PlaybackQuality.Auto, wifi))
        assertEquals("https://x/orig", renditions().pickStreamUrl(video(codec = "HEVC"), PlaybackQuality.P720, wifi))
        assertEquals(listOf(RenditionSource.Original), renditions().apply { probe(video()) }.list.value.map { it.source })
        // Still never by itself on mobile data.
        assertNull(renditions().pickStreamUrl(video(), PlaybackQuality.Auto) { true })
        // Proxies may still come, or the format is known not to play.
        assertNull(renditions().pickStreamUrl(video(status = "transcoding"), PlaybackQuality.Auto, wifi))
        assertNull(renditions().pickStreamUrl(video(name = "cam.braw"), PlaybackQuality.Auto, wifi))
        assertNull(renditions().pickStreamUrl(video(name = "a.mov", codec = "Apple ProRes 422"), PlaybackQuality.Original, wifi))
        // With a proxy, an original that may not play is never picked.
        val withProxy = video().let { it.copy(mediaLinks = it.mediaLinks!!.copy(efficient = dev.finalish.core.model.MediaLink(url = "https://x/h264_360.mp4"))) }
        assertEquals("https://x/h264_360.mp4", renditions().pickStreamUrl(withProxy, PlaybackQuality.Original, wifi))
    }
}
