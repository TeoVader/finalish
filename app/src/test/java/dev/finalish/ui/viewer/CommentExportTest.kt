package dev.finalish.ui.viewer

import dev.finalish.core.model.Comment
import dev.finalish.core.model.CommentAttachment
import dev.finalish.core.model.User
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommentExportTest {

    @Test fun `parseTimecodeToMs parses clock and SMPTE timecodes`() {
        assertEquals(83_000L, parseTimecodeToMs("01:23", 24.0))
        assertEquals(83_000L, parseTimecodeToMs("1:23", 24.0))
        assertEquals(3_723_000L, parseTimecodeToMs("1:02:03", 24.0))
        assertEquals(83_500L, parseTimecodeToMs("00:01:23:12", 24.0))
        assertNull(parseTimecodeToMs("hello", 24.0))
        assertNull(parseTimecodeToMs("12", 24.0))
        assertNull(parseTimecodeToMs("01:75", 24.0))
    }

    @Test fun `structured text export includes timestamps, authors, status, tags and replies`() {
        val c1 = Comment(
            id = "c1",
            text = "Tighten the cut here",
            timestamp = JsonPrimitive(48),
            duration = 24,
            annotation = """[{"tool":"rect"}]""",
            attachments = listOf(CommentAttachment("a1", "ref.png")),
            owner = User(id = "u1", name = "Noa"),
            replies = listOf(Comment(id = "r1", text = "On it", owner = User(id = "u2", name = "Sam"))),
        )
        val c2 = Comment(
            id = "c2",
            text = "Color looks great",
            timestamp = JsonPrimitive(240),
            completedAt = "2026-10-01T12:00:00Z",
            owner = User(id = "u2", name = "Sam"),
        )
        val text = CommentExporter.toStructuredText("Spot_v2.mp4", listOf(c1, c2), 24.0)
        assertTrue(text.contains("Spot_v2.mp4"))
        assertTrue(text.contains("Comments: 2"))
        assertTrue(text.contains("[00:00:02:00] Noa [Open]"))
        assertTrue(text.contains("Drawing"))
        assertTrue(text.contains("1 attachment"))
        assertTrue(text.contains("Tighten the cut here"))
        assertTrue(text.contains("↳ Sam: On it"))
        assertTrue(text.contains("[00:00:10:00] Sam [Done]"))
    }

    @Test fun `DaVinci Resolve CSV export formats markers and escapes RFC 4180 special chars`() {
        val c = Comment(
            id = "c1",
            text = "Fix \"sky\", line 1\nline 2",
            timestamp = JsonPrimitive(24),
            duration = 12,
            owner = User(id = "u1", name = "Noa, Colorist"),
        )
        val csv = CommentExporter.toResolveCsv("Cut_v3.mov", listOf(c), fps = 24.0, startFrame = 86_400L, dropFrame = false)
        val lines = csv.lines().filter { it.isNotEmpty() }
        assertEquals("#,Timecode In,Timecode Out,Duration,Color,Name,Notes,Status,Author", lines[0])
        assertTrue(csv.contains("1,01:00:01:00,01:00:01:12,12,Blue,Cut_v3.mov"))
        assertTrue(csv.contains("\"Fix \"\"sky\"\", line 1\nline 2\""))
        assertTrue(csv.contains("\"Noa, Colorist\""))
    }
}
