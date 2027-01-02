package dev.finalish.ui.viewer

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import dev.finalish.core.media.TranscriptCue
import dev.finalish.core.media.TranscriptParser
import dev.finalish.core.model.Asset
import dev.finalish.core.model.Comment
import dev.finalish.core.model.MediaKind
import dev.finalish.core.model.Transcription
import dev.finalish.core.model.User
import dev.finalish.ui.theme.Palette

enum class CommentFilter(@androidx.annotation.StringRes val labelRes: Int) {
    All(dev.finalish.R.string.viewer_filter_all),
    Open(dev.finalish.R.string.viewer_filter_open),
    Completed(dev.finalish.R.string.viewer_filter_done),
}
enum class PanelTab(@androidx.annotation.StringRes val labelRes: Int) {
    Comments(dev.finalish.R.string.viewer_tab_comments),
    Transcript(dev.finalish.R.string.viewer_tab_transcript),
    Info(dev.finalish.R.string.viewer_tab_info),
    Versions(dev.finalish.R.string.viewer_tab_versions),
}

enum class TranscriptExportFormat(val apiFormat: String, val extension: String, val mimeType: String) {
    Srt("srt", "srt", "application/x-subrip"),
    Vtt("vtt", "vtt", "text/vtt"),
    Txt("txt", "txt", "text/plain"),
}

@Immutable
data class TranscriptState(
    val tracks: List<Transcription> = emptyList(),
    val loading: Boolean = false,
    val selectedTrackId: String? = null,
    /** Optional translation locale override (null = track's original locale). */
    val selectedLocale: String? = null,
    val cues: List<TranscriptCue> = emptyList(),
    val cuesLoading: Boolean = false,
    val cuesError: String? = null,
    val captionsEnabled: Boolean = false,
    val query: String = "",
    val exporting: Boolean = false,
) {
    val readyTracks: List<Transcription> get() = tracks.filter { it.isReady }
    val selectedTrack: Transcription?
        get() = readyTracks.firstOrNull { it.id == selectedTrackId }
            ?: readyTracks.firstOrNull()
            ?: tracks.firstOrNull { it.id == selectedTrackId }
            ?: tracks.firstOrNull()
    val hasAnyTracks: Boolean get() = tracks.isNotEmpty()
    val hasReadyTracks: Boolean get() = readyTracks.isNotEmpty()
    val isGenerating: Boolean get() = tracks.any { it.isProcessing } && !hasReadyTracks
    val filteredCues: List<TranscriptCue> get() = TranscriptParser.search(cues, query)
}

@Immutable
data class PendingAttachment(val uri: String, val name: String, val size: Long, val mediaType: String)

@Immutable
data class ComposerState(
    val text: String = "",
    val attachTime: Boolean = true,
    val rangeStartMs: Long? = null,
    val drawing: Boolean = false,
    val shapes: List<Shape> = emptyList(),
    val redoShapes: List<Shape> = emptyList(),
    val tool: DrawTool = DrawTool.Pen,
    val color: Color = Palette.Annotation[0],
    val anchor: Offset? = null,
    val placingAnchor: Boolean = false,
    val sending: Boolean = false,
    val editing: Comment? = null,
    val attachments: List<PendingAttachment> = emptyList(),
    /** While editing: move the comment to the current playhead on save. */
    val retime: Boolean = false,
    /** While editing: the user modified or cleared the comment's range duration. */
    val rangeEdited: Boolean = false,
    /** Playhead captured when you started writing while the video kept playing. */
    val capturedMs: Long? = null,
    /** Bumped to put the cursor in the comment field (e.g. "Comment at 00:23"). */
    val focusRequest: Int = 0,
)

@Immutable
data class ViewerState(
    val versions: List<Asset> = emptyList(),
    val file: Asset? = null,
    /** Display name of the stack when opened on a version stack (preserved across version switches and renames). */
    val stackName: String? = null,
    val loading: Boolean = true,
    /** True once the full file copy from the network/cache settled (distinguishes listing copy from downloads-disabled). */
    val fileLoaded: Boolean = false,
    val error: String? = null,
    val comments: List<Comment> = emptyList(),
    val commentsLoading: Boolean = true,
    /** True while the latest network fetch for comments is still in flight (even when cached data is shown). */
    val commentsRefreshing: Boolean = true,
    val filter: CommentFilter = CommentFilter.All,
    val selectedCommentId: String? = null,
    val offlinePath: String? = null,
    val me: User? = null,
    val tab: PanelTab = PanelTab.Comments,
    val pdfPage: Int = 1,
    /** Frame.io is still transcoding: no playable link yet (polled until there is one). */
    val preparing: Boolean = false,
    /** Frame.io finished processing the file but gives this user no media for it: see [mediaState]. */
    val mediaUnavailable: Boolean = false,
    /** Video only exists as an unplayable cinema/mezzanine codec (ProRes, BRAW, R3D…) with no transcode. */
    val unplayableFormat: Boolean = false,
    /** What the user's role on the project allows (menus hide the rest). */
    val access: dev.finalish.core.model.FileAccess = dev.finalish.core.model.FileAccess.Full,
    val transcript: TranscriptState = TranscriptState(),
) {
    val kind: MediaKind get() = file?.kind ?: MediaKind.Other
    val displayName: String get() = stackName ?: file?.name.orEmpty()
    val visibleComments: List<Comment>
        get() = when (filter) {
            CommentFilter.All -> comments
            CommentFilter.Open -> comments.filter { !it.isCompleted }
            CommentFilter.Completed -> comments.filter { it.isCompleted }
        }
    val versionNumber: Int get() = versions.indexOfFirst { it.id == file?.id }.let { if (it < 0) 0 else it + 1 }
}

/** What the stage can do with a file's media. */
enum class MediaState { Ready, Preparing, Unavailable }

/**
 * [hasLink]: a usable media link (or an offline copy) exists. Without one, a file Frame.io is still
 * processing gets one later, so it is worth waiting for. A file it has finished ("transcoded") won't:
 * Frame.io answers such a request but leaves out the links it won't serve this user (for example
 * when watermarking is required), so waiting would spin forever.
 */
internal fun mediaState(file: Asset, hasLink: Boolean): MediaState = when {
    hasLink -> MediaState.Ready
    file.media.awaitsTranscode -> MediaState.Preparing
    else -> MediaState.Unavailable
}

/** Frame.io hasn't said it is done with this file (finished or failed): more links may still come. */
internal val Asset.awaitsTranscode: Boolean get() = status != "transcoded" && status != "failed" && status != "transcode_failed"
