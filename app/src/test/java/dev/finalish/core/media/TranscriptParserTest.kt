package dev.finalish.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TranscriptParserTest {

    @Test fun parsesStandardWebVttWithVoiceTagsFormattingAndMetadataBlocks() {
        val vtt = """
            WEBVTT - Demo Captions

            NOTE This is a comment block
            that spans two lines.

            STYLE
            ::cue { color: white; }

            1
            00:00:00.500 --> 00:00:04.200 align:center position:50%
            <v Narrator>At first light, <i>the tide</i> pulls back &amp; clears.</v>

            00:04.400 --> 00:09.100
            <v.lead Kai Brennan>Hold the wide frame &quot;six&quot; more frames.</v>
            Line two with <b>bold</b> text.

            01:02:03,25 --> 01:02:05,5
            Café &nbsp; résumé &lt;ok&gt;
        """.trimIndent()

        val cues = TranscriptParser.parseWebVtt("\uFEFF" + vtt.replace("\n", "\r\n"))
        assertEquals(3, cues.size)

        assertEquals(0, cues[0].index)
        assertEquals(500L, cues[0].startMs)
        assertEquals(4200L, cues[0].endMs)
        assertEquals("Narrator", cues[0].speaker)
        assertEquals("At first light, the tide pulls back & clears.", cues[0].text)

        assertEquals(1, cues[1].index)
        assertEquals(4400L, cues[1].startMs)
        assertEquals(9100L, cues[1].endMs)
        assertEquals("Kai Brennan", cues[1].speaker)
        assertEquals("Hold the wide frame \"six\" more frames.\nLine two with bold text.", cues[1].text)

        assertEquals(2, cues[2].index)
        assertEquals((3600 + 120 + 3) * 1000L + 250L, cues[2].startMs)
        assertEquals((3600 + 120 + 5) * 1000L + 500L, cues[2].endMs)
        assertNull(cues[2].speaker)
        assertEquals("Café   résumé <ok>", cues[2].text)
    }

    @Test fun activeCueAtHandlesBoundariesAndGaps() {
        val cues = listOf(
            TranscriptCue(0, 1000L, 3000L, "First"),
            TranscriptCue(1, 5000L, 8000L, "Second"),
        )
        assertNull(TranscriptParser.activeCueAt(cues, -10L))
        assertNull(TranscriptParser.activeCueAt(cues, 999L))
        assertEquals(0, TranscriptParser.activeCueAt(cues, 1000L)?.index)
        assertEquals(0, TranscriptParser.activeCueAt(cues, 2999L)?.index)
        assertNull(TranscriptParser.activeCueAt(cues, 3000L))
        assertNull(TranscriptParser.activeCueAt(cues, 4999L))
        assertEquals(1, TranscriptParser.activeCueAt(cues, 5000L)?.index)
        assertNull(TranscriptParser.activeCueAt(cues, 8000L))
    }

    @Test fun searchMatchesAccentInsensitivelyAcrossTextAndSpeaker() {
        val cues = listOf(
            TranscriptCue(0, 0L, 2000L, "La città sulla costa", speaker = "Élodie"),
            TranscriptCue(1, 2000L, 4000L, "Hold the wide shot", speaker = "Kai"),
        )
        assertEquals(2, TranscriptParser.search(cues, "   ").size)
        assertEquals(listOf(0), TranscriptParser.search(cues, "citta").map { it.index })
        assertEquals(listOf(0), TranscriptParser.search(cues, "elodie costa").map { it.index })
        assertEquals(listOf(1), TranscriptParser.search(cues, "kai wide").map { it.index })
        assertEquals(emptyList<Int>(), TranscriptParser.search(cues, "kai costa").map { it.index })
    }

    @Test fun separatesCuesAcrossWhitespaceOnlyBlankLinesAndPreservesNoteNamedIdentifiers() {
        val vtt = "WEBVTT\n\n" +
            "NOTEBOOK-1\n" +
            "00:00:01.000 --> 00:00:02.000\n" +
            "First cue\n" +
            "   \t  \n" +
            "100:00:03.000 --> 100:00:05.000\n" +
            "Second cue\n"
        val cues = TranscriptParser.parseWebVtt(vtt)
        assertEquals(2, cues.size)
        assertEquals("First cue", cues[0].text)
        assertEquals("Second cue", cues[1].text)
        assertEquals((100L * 3600L + 3L) * 1000L, cues[1].startMs)
    }

    @Test fun sortsOutOfOrderCuesByStartMsSoActiveCueBinarySearchWorks() {
        val vtt = """
            WEBVTT

            00:00:10.000 --> 00:00:12.000
            Late cue

            00:00:02.000 --> 00:00:05.000
            Early cue

            00:00:06.000 --> 00:00:08.000
            Middle cue
        """.trimIndent()
        val cues = TranscriptParser.parseWebVtt(vtt)
        assertEquals(listOf("Early cue", "Middle cue", "Late cue"), cues.map { it.text })
        assertEquals(listOf(0, 1, 2), cues.map { it.index })
        assertEquals("Early cue", TranscriptParser.activeCueAt(cues, 3000L)?.text)
        assertEquals("Middle cue", TranscriptParser.activeCueAt(cues, 7000L)?.text)
        assertEquals("Late cue", TranscriptParser.activeCueAt(cues, 11000L)?.text)
    }

    @Test fun craftedVoiceTagWithManyClassesDoesNotBacktrackOrMatchFalsely() {
        val manyClasses = ".a".repeat(40) // 80 chars of ".a" classes, no speaker
        val vtt = """
            WEBVTT

            00:00:01.000 --> 00:00:02.000
            <v$manyClasses>Plain line after crafted tag</v>

            00:00:03.000 --> 00:00:04.000
            <v$manyClasses Unclosed or no speaker

            00:00:05.000 --> 00:00:06.000
            <v.lead.highlight Kai Brennan>Multi-class speaker</v>
        """.trimIndent()

        val cues = TranscriptParser.parseWebVtt(vtt)
        assertEquals(3, cues.size)
        assertNull(cues[0].speaker)
        assertEquals("Plain line after crafted tag", cues[0].text)
        assertNull(cues[1].speaker)
        assertEquals("<v$manyClasses Unclosed or no speaker", cues[1].text)
        assertEquals("Kai Brennan", cues[2].speaker)
        assertEquals("Multi-class speaker", cues[2].text)
    }

    @Test fun aLongCueIsStillActiveAfterManyShortOnesInsideIt() {
        val title = TranscriptCue(0, 0L, 30_000L, "Title")
        val lines = (1..8).map { TranscriptCue(it, it * 2_000L, it * 2_000L + 1_000L, "Line $it") }
        val cues = listOf(title) + lines
        assertEquals("Line 8", TranscriptParser.activeCueAt(cues, 16_500L)?.text)
        assertEquals("Title", TranscriptParser.activeCueAt(cues, 20_000L)?.text)
        assertNull(TranscriptParser.activeCueAt(cues, 30_000L))
    }

    @Test fun theListDoesNotGoBackToALongCueInEveryPause() {
        // Line 3 ends and the title around it is active again: playback only went forward.
        assertEquals(true, TranscriptParser.returnsToEarlierCue(fromIndex = 3, fromMs = 6_000L, toIndex = 0, toMs = 7_000L))
        assertEquals(false, TranscriptParser.returnsToEarlierCue(fromIndex = 3, fromMs = 7_000L, toIndex = 4, toMs = 8_000L))
        // The user went back.
        assertEquals(false, TranscriptParser.returnsToEarlierCue(fromIndex = 3, fromMs = 6_000L, toIndex = 1, toMs = 2_000L))
    }
}
