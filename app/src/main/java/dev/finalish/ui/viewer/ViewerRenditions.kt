package dev.finalish.ui.viewer

import android.media.MediaCodecList
import android.os.Build
import androidx.compose.runtime.Immutable
import dev.finalish.core.data.PlaybackQuality
import dev.finalish.core.model.Asset
import dev.finalish.core.model.MediaKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

@Immutable
/** Where a rendition comes from in the file's media links. */
enum class RenditionSource { HighQuality, Efficient, H264180, Original }

/** A playable version of the file; [height] is its nominal resolution (1080 for a 1920×804 scope transcode). */
@Immutable
data class Rendition(val source: RenditionSource, val height: Int?) {
    /** The setting that plays exactly this rendition. */
    val quality: PlaybackQuality
        get() = if (source == RenditionSource.Original) PlaybackQuality.Original
        else PlaybackQuality.entries.filter { it.height != null && it.height <= (height ?: 0) }.maxByOrNull { it.height!! }
            ?: PlaybackQuality.P180

    val label: String get() = if (source == RenditionSource.Original) "Original" else height?.let { PlaybackQuality.labelFor(it) } ?: "Original"

    companion object {
        private val STANDARD = listOf(2160, 1440, 1080, 720, 540, 360, 180)

        /** Frame.io names its encodes after the resolution: …/encode/<id>/h264_1080_best.mp4. */
        fun heightFromUrl(url: String?): Int? =
            url?.let { Regex("""h264_(\d{3,4})""").find(it)?.groupValues?.get(1)?.toIntOrNull() }

        /** 1920×1080, 1920×804 and 1998×1080 are all "1080p"; portrait uses the same rule turned. */
        fun nominalHeight(width: Int, height: Int): Int? {
            if (width <= 0 || height <= 0) return null
            val long = maxOf(width, height); val short = minOf(width, height)
            val h = if (long * 9 >= short * 16) long * 9 / 16 else short
            val near = STANDARD.minBy { kotlin.math.abs(it - h) }
            return if (kotlin.math.abs(near - h) <= near * 0.15) near else h
        }
    }
}

/** The stream link for [source] in the file's media links. */
internal fun Asset.urlOf(source: RenditionSource): String? = mediaLinks?.let { l ->
    when (source) {
        RenditionSource.HighQuality -> l.highQuality?.streamUrl
        RenditionSource.Efficient -> l.efficient?.streamUrl
        RenditionSource.H264180 -> l.video180?.streamUrl
        RenditionSource.Original -> l.original?.inlineUrl ?: l.original?.downloadUrl
    }
}

/** Which of the file's renditions [url] is, or null for an offline copy or a link of an earlier read. */
internal fun Asset.sourceOf(url: String?): RenditionSource? =
    url?.let { RenditionSource.entries.firstOrNull { source -> urlOf(source) == it } }

private val EXCLUDED_PRO_EXTENSIONS = setOf("braw", "r3d", "ari", "arx", "exr", "dpx", "cin", "mxf")
private val PLAYABLE_VIDEO_CONTAINERS = setOf("mp4", "m4v", "mov", "webm", "mkv")
private val EXCLUDED_PRO_CODEC_TOKENS = listOf(
    "prores", "ap4h", "ap4x", "apch", "apcn", "apcs", "apco",
    "dnxhd", "dnxhr", "avdn",
    "braw", "blackmagic raw",
    "r3d", "redcode",
    "arriraw",
    "exr", "openexr",
    "cineform", "uncompressed", "v210", "r210", "raw",
)

/**
 * Maps a video asset's Frame.io codec metadata to an Android MediaCodec MIME type, or null if
 * the codec is a cinema/mezzanine format (ProRes, DNxHR/DNxHD, BRAW, R3D, ARRIRAW, EXR…) or unknown.
 */
internal fun originalVideoMime(file: Asset): String? {
    if (file.kind != MediaKind.Video) return null
    val ext = file.media.name.substringAfterLast('.', "").lowercase()
    if (ext in EXCLUDED_PRO_EXTENSIONS) return null
    if (ext.isNotEmpty() && ext !in PLAYABLE_VIDEO_CONTAINERS) return null

    val rawCodec = file.meta("Video Codec")?.textValue?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    if (EXCLUDED_PRO_CODEC_TOKENS.any { rawCodec.contains(it) }) return null
    val compact = rawCodec.replace(" ", "").replace("-", "").replace(".", "")
    return when {
        compact.contains("h264") || compact.contains("avc") || compact.contains("x264") -> "video/avc"
        compact.contains("h265") || compact.contains("hevc") || compact.contains("hvc1") || compact.contains("hev1") || compact.contains("x265") -> "video/hevc"
        compact.contains("vp9") || compact.contains("vp09") -> "video/x-vnd.on2.vp9"
        compact.contains("av1") || compact.contains("av01") -> "video/av01"
        else -> null
    }
}

/** Checks Android's [MediaCodecList] for a hardware-accelerated video decoder supporting [mime] at [width]×[height]. */
internal fun deviceHardwareSupportsVideo(mime: String, width: Int, height: Int): Boolean = runCatching {
    val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
    list.codecInfos.any { info ->
        if (info.isEncoder) return@any false
        val hardware = if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
        else !info.name.startsWith("OMX.google.", ignoreCase = true) && !info.name.startsWith("c2.android.", ignoreCase = true)
        if (!hardware) return@any false
        val matchedType = info.supportedTypes.firstOrNull { it.equals(mime, ignoreCase = true) } ?: return@any false
        val caps = info.getCapabilitiesForType(matchedType).videoCapabilities ?: return@any false
        if (width > 0 && height > 0) caps.isSizeSupported(width, height) else true
    }
}.getOrDefault(false)

/** True only when [file]'s original video codec & resolution are confirmed hardware-decodable on this device. */
internal fun isOriginalVideoHardwarePlayable(
    file: Asset,
    canHardwareDecode: (mime: String, width: Int, height: Int) -> Boolean = ::deviceHardwareSupportsVideo,
): Boolean {
    val mime = originalVideoMime(file) ?: return false
    val width = file.meta("Resolution - Width")?.doubleValue?.toInt() ?: 0
    val height = file.meta("Resolution - Height")?.doubleValue?.toInt() ?: 0
    return canHardwareDecode(mime, width, height)
}

/**
 * True when a video has no transcoded proxies and only an unplayable cinema/mezzanine original
 * (e.g. ProRes, DNxHR, BRAW, R3D, ARRIRAW, EXR) that the device cannot decode.
 */
internal fun isUnplayableProFormatOnly(
    file: Asset,
    canHardwareDecode: (mime: String, width: Int, height: Int) -> Boolean = ::deviceHardwareSupportsVideo,
): Boolean {
    if (file.kind != MediaKind.Video) return false
    val l = file.media.mediaLinks ?: return false
    val hasProxy = l.highQuality?.streamUrl != null || l.efficient?.streamUrl != null || l.video180?.streamUrl != null
    if (hasProxy) return false
    val hasOriginal = l.original?.hasStream == true || l.original?.hasDownload == true
    return (hasOriginal || isKnownProFormat(file)) && !isOriginalVideoHardwarePlayable(file, canHardwareDecode)
}

/**
 * True when the original is the only thing there is to play and nothing says it can't be: Frame.io has
 * finished with the file, made no proxies, and the codec isn't a known cinema format (it is often just
 * missing from the metadata). Worth a try: if the device can't decode it, the error says so.
 */
internal fun isOriginalLastResort(file: Asset): Boolean {
    if (file.kind != MediaKind.Video || file.media.awaitsTranscode || isKnownProFormat(file)) return false
    return file.urlOf(RenditionSource.Original) != null &&
        listOf(RenditionSource.HighQuality, RenditionSource.Efficient, RenditionSource.H264180).none { file.urlOf(it) != null }
}

/** A cinema/mezzanine format by its extension or codec name. */
private fun isKnownProFormat(file: Asset): Boolean {
    val ext = file.media.name.substringAfterLast('.', "").lowercase()
    val rawCodec = file.meta("Video Codec")?.textValue?.trim()?.lowercase().orEmpty()
    return ext in EXCLUDED_PRO_EXTENSIONS || EXCLUDED_PRO_CODEC_TOKENS.any { rawCodec.contains(it) }
}

/**
 * Ordered playback fallback chain on decode/stream error:
 * - Video: `Original → HighQuality → Efficient → H264180` (never falls forward into an unplayable original).
 * - Audio: `Original → HighQuality → Efficient`.
 */
internal fun nextFallbackUrl(
    file: Asset,
    failedUrl: String?,
    originalPlayable: Boolean,
    triedUrls: Set<String> = emptySet(),
): String? {
    val orig = file.urlOf(RenditionSource.Original)
    val hq = file.urlOf(RenditionSource.HighQuality)
    val eff = file.urlOf(RenditionSource.Efficient)
    val v180 = file.urlOf(RenditionSource.H264180)
    val chain = when (file.kind) {
        MediaKind.Audio -> listOfNotNull(orig.takeIf { it == failedUrl }, hq, eff).distinct()
        MediaKind.Video -> listOfNotNull(orig.takeIf { originalPlayable || it == failedUrl }, hq, eff, v180).distinct()
        else -> emptyList()
    }
    if (chain.isEmpty()) return null
    val idx = failedUrl?.let { chain.indexOf(it) } ?: -1
    val candidates = if (idx >= 0) chain.drop(idx + 1) else chain.filter { it != failedUrl }
    return candidates.firstOrNull { it !in triedUrls }
}

/** The renditions a video offers, with their real heights, and the one to play for a quality setting. */
internal class Renditions(
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
    private val canHardwareDecode: (mime: String, width: Int, height: Int) -> Boolean = ::deviceHardwareSupportsVideo,
) {
    private val _list = MutableStateFlow<List<Rendition>>(emptyList())
    /** Renditions the API exposes for this file, with their real decoded heights. */
    val list: StateFlow<List<Rendition>> = _list.asStateFlow()
    private var probedFor: String? = null

    fun isOriginalPlayable(f: Asset): Boolean = isOriginalVideoHardwarePlayable(f, canHardwareDecode)

    /** Whether the original may be streamed: surely playable here, or the only thing left to try. */
    private fun canTryOriginal(f: Asset): Boolean = isOriginalPlayable(f) || isOriginalLastResort(f)

    /** Labels a rendition the URL didn't name, once the decoder reports its size. */
    fun setHeight(source: RenditionSource, nominal: Int) =
        _list.update { list -> list.map { if (it.source == source) it.copy(height = nominal) else it } }

    /** Re-evaluates whether Original should be listed once full metadata (Video Codec / Resolution) arrives. */
    fun refreshOriginal(f: Asset) {
        if (probedFor != f.id || f.kind != MediaKind.Video) return
        val eligible = f.urlOf(RenditionSource.Original) != null && canTryOriginal(f)
        _list.update { current ->
            val hasOrig = current.any { it.source == RenditionSource.Original }
            when {
                eligible && !hasOrig -> listOf(Rendition(RenditionSource.Original, null)) + current
                !eligible && hasOrig -> current.filter { it.source != RenditionSource.Original }
                else -> current
            }
        }
    }

    fun probe(f: Asset, onResolved: (() -> Unit)? = null) {
        if (f.kind != MediaKind.Video) return
        if (probedFor == f.id) {
            refreshOriginal(f)
            return
        }
        probedFor = f.id
        val origPlayable = canTryOriginal(f)
        val proxySources = RenditionSource.entries
            .filter { it != RenditionSource.Original }
            .mapNotNull { src -> f.urlOf(src)?.let { src to it } }
        val originalEntry = if (origPlayable && f.urlOf(RenditionSource.Original) != null) {
            listOf(Rendition(RenditionSource.Original, null))
        } else emptyList()
        // The encode name gives the resolution right away; 180 is in the link's own name.
        _list.value = originalEntry + proxySources.map { (src, url) ->
            Rendition(
                src,
                when (src) {
                    RenditionSource.H264180 -> 180
                    RenditionSource.Original -> null
                    else -> Rendition.heightFromUrl(url)
                },
            )
        }
        proxySources.filter { (src, _) -> _list.value.firstOrNull { it.source == src }?.height == null }.forEach { (src, url) ->
            scope.launch(Dispatchers.IO) {
                val height = encodeHeightBehindRedirect(url)
                // Only for the version still on screen: another one's height would mislabel its renditions.
                if (height != null && probedFor == f.id) {
                    _list.update { list -> list.map { if (it.source == src && it.height == null) it.copy(height = height) else it } }
                    onResolved?.invoke()
                }
            }
        }
    }

    /** Short links redirect to the named encode; read the name without downloading anything. */
    private fun encodeHeightBehindRedirect(url: String): Int? = runCatching {
        val client = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
        client.newCall(okhttp3.Request.Builder().url(url).head().build()).execute().use { Rendition.heightFromUrl(it.header("Location")) }
    }.getOrNull()

    /** The link to stream [f] from at [quality]; [metered] is asked for Auto (never auto-picks Original on cellular). */
    fun pickStreamUrl(f: Asset, quality: PlaybackQuality, metered: () -> Boolean): String? {
        // Quality levels don't apply to audio.
        if (f.kind == MediaKind.Audio) return audioStreamUrl(f)
        val l = f.mediaLinks ?: return null
        val hq = l.highQuality?.streamUrl
        val eff = l.efficient?.streamUrl
        val v180 = l.video180?.streamUrl
        val orig = f.urlOf(RenditionSource.Original).takeIf { canTryOriginal(f) }
        return when (quality) {
            PlaybackQuality.Original -> orig ?: hq ?: eff ?: v180
            PlaybackQuality.Auto -> {
                if (metered()) eff ?: hq ?: v180
                else hq ?: eff ?: orig ?: v180
            }
            else -> {
                val target = quality.height!!
                // The closest proxy rendition at or below the target, else the smallest one.
                val known = _list.value.filter { it.source != RenditionSource.Original && it.height != null }
                val pick = known.filter { it.height!! <= target }.maxByOrNull { it.height!! } ?: known.minByOrNull { it.height!! }
                pick?.let { f.urlOf(it.source) } ?: when {
                    target >= 720 -> hq ?: eff
                    target >= 360 -> eff ?: hq
                    else -> v180 ?: eff ?: hq
                } ?: orig ?: v180
            }
        }
    }
}

/** Audio containers Android plays natively; anything else uses Frame.io's AAC transcode. */
private val PLAYABLE_AUDIO = setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "oga", "opus")

/**
 * The URL to play an audio file from, for the viewer and Compare alike. Originals Android decodes
 * play as uploaded (exact sample rate and channels; the AAC transcode sometimes answers 403); others
 * (WMA, AIFF…) use Frame.io's AAC transcode, with the original only as a last resort.
 */
internal fun audioStreamUrl(f: Asset): String? {
    val l = f.mediaLinks ?: return null
    val hq = l.highQuality?.streamUrl
    val eff = l.efficient?.streamUrl
    val orig = l.original?.inlineUrl ?: l.original?.downloadUrl
    val ext = f.media.name.substringAfterLast('.', "").lowercase()
    return if (ext in PLAYABLE_AUDIO) orig ?: hq ?: eff else hq ?: eff ?: orig
}
