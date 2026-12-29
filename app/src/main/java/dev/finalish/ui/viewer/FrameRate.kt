package dev.finalish.ui.viewer

import dev.finalish.core.model.Asset
import dev.finalish.core.util.Format

/** The file's frame rate from its master metadata ("Frame Rate" or "FPS"), preferred over transcoded proxy FPS. */
internal fun Asset.metadataFps(): Double? {
    val meta = media.metadata.firstOrNull { it.name.contains("frame rate", true) || it.name.equals("fps", true) } ?: return null
    return meta.doubleValue ?: meta.textValue?.filter { it.isDigit() || it == '.' }?.toDoubleOrNull()
}

private val START_TC_FIELDS = setOf("start time", "timecode", "start_timecode", "start timecode", "timecode start")

/** Source start timecode offset in frames, parsed from Frame.io metadata ("Start Time" / "Timecode" / "start_timecode"). */
internal fun Asset.startTimecodeFrame(fps: Double): Long {
    val raw = media.metadata.firstOrNull { f ->
        START_TC_FIELDS.any { f.name.equals(it, ignoreCase = true) }
    }?.textValue?.trim()?.takeIf { it.isNotEmpty() } ?: return 0L
    return Format.timecodeToFrame(raw, fps)?.toLong()?.coerceAtLeast(0L) ?: 0L
}
