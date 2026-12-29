package dev.finalish.ui.viewer

import android.app.Application
import dev.finalish.core.data.FrameioRepository
import dev.finalish.core.model.Asset
import dev.finalish.core.model.Comment
import dev.finalish.core.util.Format
import dev.finalish.ui.messageFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * What the viewer's parts (comments, metadata, file actions) share with [ViewerViewModel]:
 * the asset it was opened on, its state, the player and the snackbar channel.
 */
internal class ViewerSession(
    val app: Application,
    val scope: CoroutineScope,
    val repo: FrameioRepository,
    val player: PlayerController,
) {
    var account = ""
    /** The asset the viewer was opened on (a version stack's id for a stack). */
    var boundId = ""
    var boundType = "file"
    val state = MutableStateFlow(ViewerState())
    val messages = messageFlow()

    fun str(@androidx.annotation.StringRes id: Int, vararg args: Any): String =
        if (args.isEmpty()) app.getString(id) else app.getString(id, *args)

    fun plural(@androidx.annotation.PluralsRes id: Int, n: Int): String = app.resources.getQuantityString(id, n, n)

    /** Frames per second: master metadata first (exact 23.976/29.97), then decoder info, then 24. */
    fun fps(): Double {
        state.value.file?.metadataFps()?.takeIf { it > 1.0 }?.let { return it }
        player.frameRate.takeIf { it > 1f }?.let { return it.toDouble() }
        return 24.0
    }

    /** Source start timecode (frame offset + explicit NDF/DF flag) when present in metadata. */
    fun sourceTimecode(): SourceTimecode = state.value.file?.sourceTimecode(fps()) ?: SourceTimecode()

    /** Source start timecode offset in frames, or 0 when absent. */
    fun startTimecodeFrame(): Long = sourceTimecode().startFrame

    fun commentMs(c: Comment): Long? {
        val fps = fps()
        val frame = c.frame ?: c.timecode?.let { Format.timecodeToFrame(it, fps) } ?: return null
        return Format.framesToMs(frame, fps)
    }

    /** The asset as the user sees it in the folder (the stack for version stacks). */
    fun browsedAsset(): Asset? {
        val s = state.value
        val f = s.file ?: return null
        return if (boundType == "version_stack") f.copy(id = boundId, type = "version_stack", name = s.stackName ?: f.name) else f
    }
}
