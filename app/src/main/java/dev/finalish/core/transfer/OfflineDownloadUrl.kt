package dev.finalish.core.transfer

import dev.finalish.core.model.Asset
import dev.finalish.core.model.MediaKind

/** Chosen URL and matching file extension for an offline copy. */
internal data class OfflineDownloadTarget(val url: String, val extension: String)

/**
 * Picks the URL and file extension for an offline copy. A playback URL never grants permission
 * to retain a copy. Audio transcoded to AAC (`highQuality`/`efficient`) is saved as `.m4a` so
 * external players open it cleanly instead of seeing AAC bytes under `.wav`/`.flac`.
 */
internal fun offlineDownloadTarget(a: Asset): OfflineDownloadTarget? {
    val l = a.mediaLinks ?: return null
    val original = l.original?.downloadUrl ?: return null
    val (url, transcoded) = when (a.kind) {
        MediaKind.Video, MediaKind.Audio -> {
            val rendition = l.highQuality?.downloadUrl ?: l.efficient?.downloadUrl
            if (rendition != null) rendition to true else original to false
        }
        else -> original to false
    }
    val ext = when {
        a.kind == MediaKind.Video -> "mp4"
        a.kind == MediaKind.Audio && transcoded -> "m4a"
        else -> a.name.substringAfterLast('.', "").lowercase()
            .takeIf { it.length in 1..5 && '.' in a.name }
            ?: when (a.kind) {
                MediaKind.Image -> "jpg"
                MediaKind.Audio -> "m4a"
                MediaKind.Pdf -> "pdf"
                else -> "bin"
            }
    }
    return OfflineDownloadTarget(url, ext)
}

/** A playback URL never grants permission to retain a copy. */
internal fun offlineDownloadUrl(a: Asset): String? = offlineDownloadTarget(a)?.url

