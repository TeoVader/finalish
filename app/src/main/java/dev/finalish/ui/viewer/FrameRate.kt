package dev.finalish.ui.viewer

import dev.finalish.core.model.Asset
import dev.finalish.core.util.Format

/** The file's frame rate from its master metadata ("Frame Rate" or "FPS"), preferred over transcoded proxy FPS. */
internal fun Asset.metadataFps(): Double? {
    val meta = media.metadata.firstOrNull { it.name.contains("frame rate", true) || it.name.equals("fps", true) } ?: return null
    return meta.doubleValue ?: meta.textValue?.filter { it.isDigit() || it == '.' }?.toDoubleOrNull()
}

private val START_TC_FIELDS = setOf("start time", "timecode", "start_timecode", "start timecode", "timecode start")

/**
 * Source start timecode parsed from metadata, keeping both the 0-based [startFrame] and whether
 * the source timecode explicitly used drop-frame (`;`) or non-drop-frame (`:`), or null if absent.
 */
internal data class SourceTimecode(val startFrame: Long = 0L, val dropFrame: Boolean? = null)

/** Parses source start timecode and its NDF/DF flag from Frame.io metadata. */
internal fun Asset.sourceTimecode(fps: Double): SourceTimecode {
    val raw = media.metadata.firstOrNull { f ->
        START_TC_FIELDS.any { f.name.equals(it, ignoreCase = true) }
    }?.textValue?.trim()?.takeIf { it.isNotEmpty() } ?: return SourceTimecode()
    val frame = Format.timecodeToFrame(raw, fps)?.toLong()?.coerceAtLeast(0L) ?: return SourceTimecode()
    return SourceTimecode(startFrame = frame, dropFrame = ';' in raw)
}

/** Source start timecode offset in frames, parsed from Frame.io metadata ("Start Time" / "Timecode" / "start_timecode"). */
internal fun Asset.startTimecodeFrame(fps: Double): Long = sourceTimecode(fps).startFrame
