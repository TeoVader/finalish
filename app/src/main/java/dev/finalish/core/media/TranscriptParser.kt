package dev.finalish.core.media

import androidx.compose.runtime.Immutable
import dev.finalish.core.util.SearchText

/** One timed caption/transcript cue parsed from WebVTT. */
@Immutable
data class TranscriptCue(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val speaker: String? = null,
)

/**
 * Pure-Kotlin WebVTT parser and cue search helper.
 * Supports `HH:MM:SS.mmm` and `MM:SS.mmm` timestamps, `<v Speaker>` voice tags,
 * `NOTE`/`STYLE`/`REGION` blocks, cue settings, and diacritic-insensitive search via [SearchText].
 */
object TranscriptParser {
    private val TIMING_LINE = Regex(
        """^\s*(\d+:)?(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(\d+:)?(\d{2}):(\d{2})[.,](\d{1,3})(?:\s.*)?$""",
    )
    private val BLOCK_SEPARATOR = Regex("""\n[ \t]*\n+""")
    private val VOICE_TAG = Regex("""^<v(?:\.[^>\s.]+)*\s+([^>]+)>""")
    private val ANY_TAG = Regex("""<[^>]+>""")

    fun parseWebVtt(raw: String): List<TranscriptCue> {
        if (raw.isBlank()) return emptyList()
        val normalized = raw
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        val blocks = normalized.split(BLOCK_SEPARATOR)
        val parsed = ArrayList<TranscriptCue>()
        for (block in blocks) {
            val lines = block.split('\n').map { it.trimEnd() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val first = lines.first().trim()
            if (first.startsWith("WEBVTT") ||
                first == "NOTE" || first.startsWith("NOTE ") || first.startsWith("NOTE\t") ||
                first == "STYLE" || first == "REGION" ||
                first.startsWith("STYLE ") || first.startsWith("REGION ")
            ) {
                continue
            }
            val timingIdx = lines.indexOfFirst { "-->" in it }
            if (timingIdx < 0) continue
            val timing = parseTimingLine(lines[timingIdx]) ?: continue
            val payloadLines = lines.subList(timingIdx + 1, lines.size)
            if (payloadLines.isEmpty()) continue

            var speaker: String? = null
            val cleanedLines = payloadLines.mapNotNull { line ->
                var s = line.trim()
                if (speaker == null) {
                    val m = VOICE_TAG.find(s)
                    if (m != null) {
                        speaker = unescape(m.groupValues[1].trim()).takeIf { it.isNotEmpty() }
                        s = s.removeRange(m.range)
                    }
                }
                s = ANY_TAG.replace(s, "")
                s = unescape(s).trim()
                s.takeIf { it.isNotEmpty() }
            }
            val text = cleanedLines.joinToString("\n").trim()
            if (text.isEmpty()) continue
            parsed += TranscriptCue(
                index = parsed.size,
                startMs = timing.first,
                endMs = timing.second,
                text = text,
                speaker = speaker,
            )
        }
        val alreadySorted = parsed.zipWithNext().all { (a, b) -> a.startMs <= b.startMs }
        return if (alreadySorted) {
            parsed
        } else {
            parsed.sortedBy { it.startMs }.mapIndexed { idx, cue -> cue.copy(index = idx) }
        }
    }

    /** Returns the cue active at [positionMs], or `null` when between cues. */
    fun activeCueAt(cues: List<TranscriptCue>, positionMs: Long): TranscriptCue? {
        if (cues.isEmpty() || positionMs < 0L) return null
        // Binary search by startMs to find the last cue starting at or before positionMs.
        var lo = 0
        var hi = cues.lastIndex
        var candidate = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= positionMs) {
                candidate = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (candidate < 0) return null
        // Then walk backwards: a long cue (a title) can have any number of short ones inside it.
        for (i in candidate downTo 0) {
            val c = cues[i]
            if (positionMs >= c.startMs && (positionMs < c.endMs || (c.startMs == c.endMs && positionMs == c.startMs))) {
                return c
            }
        }
        return null
    }

    /**
     * True when playback going forward came back to a cue it had already passed: a long one (a title)
     * is active again in every pause between the short ones inside it. The list stays where it is.
     */
    fun returnsToEarlierCue(fromIndex: Int, fromMs: Long, toIndex: Int, toMs: Long): Boolean =
        toIndex < fromIndex && toMs >= fromMs

    /** Accent-insensitive, multi-token AND search across cue text and speaker name. */
    fun search(cues: List<TranscriptCue>, query: String): List<TranscriptCue> {
        if (query.isBlank()) return cues
        return cues.filter { SearchText.matches(query, it.text, it.speaker) }
    }

    internal fun parseTimingLine(line: String): Pair<Long, Long>? {
        val m = TIMING_LINE.matchEntire(line) ?: return null
        val startMs = toMs(
            hours = m.groupValues[1].removeSuffix(":").toLongOrNull() ?: 0L,
            minutes = m.groupValues[2].toLongOrNull() ?: return null,
            seconds = m.groupValues[3].toLongOrNull() ?: return null,
            millis = normalizeMillis(m.groupValues[4]),
        )
        val endMs = toMs(
            hours = m.groupValues[5].removeSuffix(":").toLongOrNull() ?: 0L,
            minutes = m.groupValues[6].toLongOrNull() ?: return null,
            seconds = m.groupValues[7].toLongOrNull() ?: return null,
            millis = normalizeMillis(m.groupValues[8]),
        )
        if (endMs < startMs) return null
        return startMs to endMs
    }

    private fun normalizeMillis(raw: String): Long = when (raw.length) {
        1 -> (raw.toLongOrNull() ?: 0L) * 100L
        2 -> (raw.toLongOrNull() ?: 0L) * 10L
        else -> raw.take(3).toLongOrNull() ?: 0L
    }

    private fun toMs(hours: Long, minutes: Long, seconds: Long, millis: Long): Long =
        ((hours * 3600L) + (minutes * 60L) + seconds) * 1000L + millis

    private fun unescape(text: String): String = text
        .replace("&nbsp;", " ")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&amp;", "&")
}
