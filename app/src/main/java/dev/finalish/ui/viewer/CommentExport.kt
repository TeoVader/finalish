package dev.finalish.ui.viewer

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import dev.finalish.R
import dev.finalish.core.model.Comment
import dev.finalish.core.model.author
import dev.finalish.core.util.Format
import java.io.File
import java.util.Locale

enum class CommentExportFormat { Text, ResolveCsv }

/**
 * Parses a timecode or clock string entered by the user into milliseconds:
 * - SMPTE timecode: `HH:MM:SS:FF` / `HH:MM:SS;FF`
 * - Clock: `MM:SS` (e.g. `01:23`) or `H:MM:SS` (e.g. `1:02:03`)
 */
fun parseTimecodeToMs(raw: String, fps: Double = 24.0): Long? {
    val s = raw.trim()
    if (s.isEmpty() || !s.all { it.isDigit() || it == ':' || it == ';' }) return null
    if (':' !in s && ';' !in s) return null
    Format.timecodeToFrame(s, fps)?.let { frame ->
        return Format.framesToMs(frame, fps)
    }
    if (';' in s) return null
    val parts = s.split(':').map { it.toLongOrNull() ?: return null }
    return when (parts.size) {
        2 -> {
            val (m, sec) = parts
            if (m < 0 || sec !in 0..59) null else (m * 60L + sec) * 1_000L
        }
        3 -> {
            val (h, m, sec) = parts
            if (h < 0 || m !in 0..59 || sec !in 0..59) null else (h * 3600L + m * 60L + sec) * 1_000L
        }
        else -> null
    }
}

/** Formats comments for sharing as structured plain text or DaVinci Resolve Marker CSV. */
object CommentExporter {

    fun toStructuredText(
        fileName: String,
        comments: List<Comment>,
        fps: Double,
        timeOf: (Comment) -> String? = { c -> commentTimeLabel(c, fps) },
    ): String {
        val sb = StringBuilder()
        sb.append(fileName).append('\n')
        sb.append("Comments: ").append(comments.size).append("\n\n")
        comments.forEachIndexed { index, c ->
            val loc = timeOf(c) ?: c.page?.let { "p.$it" }
            val status = if (c.isCompleted) "[Done]" else "[Open]"
            sb.append(index + 1).append(". ")
            if (loc != null) sb.append('[').append(loc).append("] ")
            sb.append(c.author.displayName).append(' ').append(status)
            val tags = buildList {
                if (!c.annotation.isNullOrBlank()) add("Drawing")
                if (c.anchor != null) add("Pinned")
                if ((c.duration ?: 0) > 0) add(String.format(Locale.US, "Range %.1fs", (c.duration ?: 0) / fps.coerceAtLeast(1.0)))
                val attCount = c.attachments?.size ?: 0
                if (attCount > 0) add("$attCount attachment${if (attCount == 1) "" else "s"}")
            }
            if (tags.isNotEmpty()) sb.append(" (").append(tags.joinToString(", ")).append(')')
            sb.append('\n')
            if (c.text.isNotBlank()) sb.append("   ").append(c.text.replace("\n", "\n   ")).append('\n')
            c.replies.forEach { r ->
                sb.append("   ↳ ").append(r.author.displayName).append(": ").append(r.text.replace("\n", " ")).append('\n')
            }
            sb.append('\n')
        }
        return sb.toString().trimEnd() + "\n"
    }

    /**
     * DaVinci Resolve Marker CSV format:
     * `#,Timecode In,Timecode Out,Duration,Color,Name,Notes,Status,Author`
     */
    fun toResolveCsv(
        fileName: String,
        comments: List<Comment>,
        fps: Double,
        startFrame: Long = 0L,
        dropFrame: Boolean? = null,
    ): String {
        val f = fps.coerceAtLeast(1.0)
        val df = dropFrame ?: Format.isDropFrameFps(f)
        val sb = StringBuilder()
        sb.append("#,Timecode In,Timecode Out,Duration,Color,Name,Notes,Status,Author\n")
        comments.forEachIndexed { index, c ->
            val relFrame = c.frame?.toLong() ?: c.timecode?.let { Format.timecodeToFrame(it, f)?.toLong() } ?: 0L
            val inFrame = (relFrame + startFrame).coerceAtLeast(0L)
            val durFrames = (c.duration ?: 1).coerceAtLeast(1).toLong()
            val outFrame = inFrame + durFrames
            val tcIn = Format.frameToTimecode(inFrame, f, df)
            val tcOut = Format.frameToTimecode(outFrame, f, df)
            val color = if (c.isCompleted) "Green" else "Blue"
            val status = if (c.isCompleted) "Completed" else "Open"
            val author = c.author.displayName
            val notes = buildString {
                append(c.text)
                if (c.replies.isNotEmpty()) {
                    if (isNotEmpty()) append(" | ")
                    append(c.replies.joinToString(" | ") { "${it.author.displayName}: ${it.text}" })
                }
            }
            val row = listOf(
                (index + 1).toString(),
                tcIn,
                tcOut,
                durFrames.toString(),
                color,
                fileName,
                notes,
                status,
                author,
            )
            sb.append(row.joinToString(",") { csvEscape(it) }).append('\n')
        }
        return sb.toString()
    }

    private fun commentTimeLabel(c: Comment, fps: Double): String? {
        val frame = c.frame ?: c.timecode?.let { Format.timecodeToFrame(it, fps) } ?: return null
        return Format.frameToTimecode(frame.toLong(), fps)
    }

    internal fun csvEscape(value: String): String {
        val safe = if (isFormulaTrigger(value)) "'$value" else value
        val needsQuotes = safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (!needsQuotes) safe else "\"" + safe.replace("\"", "\"\"") + "\""
    }

    /** Neutralizes CSV formula injection (`=`, `+`, `-`, `@`, `\t`, `\r`, even after leading spaces). */
    private fun isFormulaTrigger(value: String): Boolean {
        val first = value.firstOrNull() ?: return false
        if (first == '\t' || first == '\r') return true
        val lead = value.trimStart(' ', '\t', '\r').firstOrNull() ?: return false
        return lead == '=' || lead == '+' || lead == '-' || lead == '@'
    }
}

/** Shares exported comments via the Android system share sheet. */
internal fun shareCommentExport(
    context: Context,
    fileName: String,
    format: CommentExportFormat,
    content: String,
) {
    val base = Format.safeFileName(fileName.substringBeforeLast('.'), "comments")
    val intent = when (format) {
        CommentExportFormat.Text -> Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "$base - Comments")
            putExtra(Intent.EXTRA_TEXT, content)
        }
        CommentExportFormat.ResolveCsv -> {
            val dir = File(context.cacheDir, "exports").apply { mkdirs() }
            val out = File(dir, "${base}_markers.csv")
            out.writeText(content)
            val uri = runCatching {
                FileProvider.getUriForFile(context, context.packageName + ".files", out)
            }.getOrNull()
            if (uri != null) {
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/csv"
                    putExtra(Intent.EXTRA_SUBJECT, "${base}_markers.csv")
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "${base}_markers.csv")
                    putExtra(Intent.EXTRA_TEXT, content)
                }
            }
        }
    }
    val title = context.getString(R.string.viewer_export_comments)
    context.startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
