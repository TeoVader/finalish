package dev.finalish.core.transfer

import dev.finalish.core.data.OfflineQuality
import dev.finalish.core.model.Asset
import dev.finalish.core.model.MediaKind

/** Chosen URL and matching file extension for an offline copy. */
internal data class OfflineDownloadTarget(val url: String, val extension: String)

/**
 * Picks the URL and file extension for an offline copy. A playback URL never grants permission
 * to retain a copy. With [OfflineQuality.Standard], video and audio prefer Frame.io's compressed
 * proxies (`highQuality`/`efficient`, saving audio as `.m4a`). With [OfflineQuality.Original],
 * the source file is downloaded directly with its original extension.
 */
internal fun offlineDownloadTarget(
    a: Asset,
    quality: OfflineQuality = OfflineQuality.Standard,
): OfflineDownloadTarget? {
    val l = a.mediaLinks ?: return null
    val original = l.original?.downloadUrl ?: return null
    val (url, transcoded) = when {
        quality == OfflineQuality.Original -> original to false
        a.kind == MediaKind.Video || a.kind == MediaKind.Audio -> {
            val rendition = l.highQuality?.downloadUrl ?: l.efficient?.downloadUrl
            if (rendition != null) rendition to true else original to false
        }
        else -> original to false
    }
    val sourceExt = a.name.substringAfterLast('.', "").lowercase()
        .takeIf { it.length in 1..6 && '.' in a.name }
    val ext = when {
        a.kind == MediaKind.Video && transcoded -> "mp4"
        a.kind == MediaKind.Audio && transcoded -> "m4a"
        else -> sourceExt ?: when (a.kind) {
            MediaKind.Video -> "mp4"
            MediaKind.Image -> "jpg"
            MediaKind.Audio -> "m4a"
            MediaKind.Pdf -> "pdf"
            else -> "bin"
        }
    }
    return OfflineDownloadTarget(url, ext)
}

/** A playback URL never grants permission to retain a copy. */
internal fun offlineDownloadUrl(a: Asset, quality: OfflineQuality = OfflineQuality.Standard): String? =
    offlineDownloadTarget(a, quality)?.url

