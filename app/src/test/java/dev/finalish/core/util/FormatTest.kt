package dev.finalish.core.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class FormatTest {

    @Test fun bytes() {
        assertEquals("512 B", Format.bytes(512, java.util.Locale.US))
        assertEquals("1.0 KB", Format.bytes(1000, java.util.Locale.US))
        assertEquals("82.8 MB", Format.bytes(82_837_504, java.util.Locale.US))
        assertEquals("2.3 GB", Format.bytes(2_254_857_830, java.util.Locale.US))
        assertEquals("2.0 GB", Format.bytes(2_000_000_000, java.util.Locale.US))
        assertEquals("535 MB", Format.bytes(534_773_760, java.util.Locale.US))
    }

    @Test fun bytesRespectsLocale() {
        assertEquals("2.0 GB", Format.bytes(2_000_000_000, java.util.Locale.US))
        assertEquals("2,0 GB", Format.bytes(2_000_000_000, java.util.Locale.ITALY))
        assertEquals("82,8 MB", Format.bytes(82_837_504, java.util.Locale.GERMANY))
        assertEquals("535 MB", Format.bytes(534_773_760, java.util.Locale.ITALY))
    }

    @Test fun bytesClampsUnknownSize() {
        assertEquals("0 B", Format.bytes(-1))
        assertEquals("0 B", Format.bytes(Long.MIN_VALUE))
    }

    @Test fun timecodeAt24fps() {
        assertEquals("00:00:00:00", Format.timecode(0, 24.0))
        assertEquals("00:00:01:12", Format.timecode(1_500, 24.0))
        assertEquals("01:00:00:00", Format.timecode(3_600_000, 24.0))
    }

    @Test fun timecodeAt23976RoundsToTwentyFourFrames() {
        // Frame numbers from 23.976 fps keep a 24-frame second in the readout.
        assertEquals("00:00:01:00", Format.timecode(1_001, 23.976))
    }

    @Test fun frameConversionsRoundTrip() {
        for (frame in listOf(0, 1, 23, 24, 1_000, 86_399)) {
            assertEquals(frame, Format.msToFrame(Format.framesToMs(frame, 25.0), 25.0))
            assertEquals(frame, Format.msToFrame(Format.framesToMs(frame, 23.976), 23.976))
        }
    }

    @Test fun timecodeToFrame() {
        assertEquals(36, Format.timecodeToFrame("00:00:01:12", 24.0))
        assertEquals(36, Format.timecodeToFrame("00:00:01;12", 24.0))
        assertEquals(null, Format.timecodeToFrame("1:12", 24.0))
    }

    @Test fun smpteDropFrame2997Transitions() {
        val fps = 30_000.0 / 1001.0
        assertEquals(true, Format.isDropFrameFps(29.97))
        assertEquals(true, Format.isDropFrameFps(fps))
        assertEquals(false, Format.isDropFrameFps(30.0))
        assertEquals(false, Format.isDropFrameFps(23.976))

        // Minute 0 -> Minute 1 drops frames 00 and 01: 00:00:59;29 -> 00:01:00;02
        assertEquals("00:00:00;00", Format.frameToTimecode(0, fps))
        assertEquals("00:00:59;29", Format.frameToTimecode(1_799, fps))
        assertEquals("00:01:00;02", Format.frameToTimecode(1_800, fps))
        assertEquals("00:01:00;03", Format.frameToTimecode(1_801, fps))

        // Minute 9 -> Minute 10 does NOT drop: 00:09:59;29 -> 00:10:00;00
        assertEquals("00:09:59;29", Format.frameToTimecode(17_981, fps))
        assertEquals("00:10:00;00", Format.frameToTimecode(17_982, fps))
        assertEquals("00:10:00;01", Format.frameToTimecode(17_983, fps))
        assertEquals("00:10:00;02", Format.frameToTimecode(17_984, fps))

        // 1 hour at 29.97 DF = 107,892 frames
        assertEquals("01:00:00;00", Format.frameToTimecode(107_892, fps))
    }

    @Test fun smpteDropFrame5994Transitions() {
        val fps = 60_000.0 / 1001.0
        assertEquals(true, Format.isDropFrameFps(59.94))
        assertEquals(true, Format.isDropFrameFps(fps))
        assertEquals(false, Format.isDropFrameFps(60.0))

        // Minute 0 -> Minute 1 drops 4 frames (00..03): 00:00:59;59 -> 00:01:00;04
        assertEquals("00:00:59;59", Format.frameToTimecode(3_599, fps))
        assertEquals("00:01:00;04", Format.frameToTimecode(3_600, fps))

        // Minute 9 -> Minute 10 does NOT drop: 00:09:59;59 -> 00:10:00;00
        assertEquals("00:09:59;59", Format.frameToTimecode(35_963, fps))
        assertEquals("00:10:00;00", Format.frameToTimecode(35_964, fps))
    }

    @Test fun timecodeRoundTripsForDropAndNonDrop() {
        val df2997 = 30_000.0 / 1001.0
        val df5994 = 60_000.0 / 1001.0
        val samples = listOf(0, 1, 29, 30, 1_799, 1_800, 1_801, 3_599, 3_600, 17_981, 17_982, 17_983, 35_963, 35_964, 107_892)
        for (f in samples) {
            assertEquals(f, Format.timecodeToFrame(Format.frameToTimecode(f.toLong(), df2997), df2997))
            assertEquals(f, Format.timecodeToFrame(Format.frameToTimecode(f.toLong(), df5994), df5994))
            assertEquals(f, Format.timecodeToFrame(Format.frameToTimecode(f.toLong(), 24.0), 24.0))
        }
        // Semicolon (DF) vs colon (NDF) at 29.97 must parse differently after minute 1.
        assertEquals(1_800, Format.timecodeToFrame("00:01:00;02", df2997))
        assertEquals(1_802, Format.timecodeToFrame("00:01:00:02", df2997))
    }

    @Test fun startTimecodeOffsetAddsToPlaybackTime() {
        val start1h24 = Format.timecodeToFrame("01:00:00:00", 24.0)!!.toLong()
        assertEquals(86_400L, start1h24)
        assertEquals("01:00:00:00", Format.timecode(0L, 24.0, startFrame = start1h24))
        assertEquals("01:00:01:12", Format.timecode(1_500L, 24.0, startFrame = start1h24))

        val df = 30_000.0 / 1001.0
        val start1hDf = Format.timecodeToFrame("01:00:00;00", df)!!.toLong()
        assertEquals("01:00:00;00", Format.timecode(0L, df, startFrame = start1hDf, dropFrame = true))

        // 29.97 clip with an NDF Start TC ("01:00:00:00") must display "01:00:00:00" at 0ms, NOT "01:00:03;18".
        val start1hNdf = Format.timecodeToFrame("01:00:00:00", df)!!.toLong()
        assertEquals(108_000L, start1hNdf)
        assertEquals("01:00:00:00", Format.timecode(0L, df, startFrame = start1hNdf, dropFrame = false))
    }

    @Test fun timecodeToFrameRejectsInvalidRangesMisplacedSemicolonsAndDroppedFrames() {
        val df2997 = 30_000.0 / 1001.0
        val df5994 = 60_000.0 / 1001.0

        // Out-of-range components
        assertEquals(null, Format.timecodeToFrame("00:00:00:99", 24.0))
        assertEquals(null, Format.timecodeToFrame("00:00:00:24", 24.0))
        assertEquals(null, Format.timecodeToFrame("00:60:00:00", 24.0))
        assertEquals(null, Format.timecodeToFrame("00:00:60:00", 24.0))

        // Semicolon not in the frames separator position
        assertEquals(null, Format.timecodeToFrame("00;01:00:02", df2997))
        assertEquals(null, Format.timecodeToFrame("00:01;00;02", df2997))

        // Non-existent dropped frames at 29.97 DF (00 and 01 on non-10th minutes)
        assertEquals(null, Format.timecodeToFrame("00:01:00;00", df2997))
        assertEquals(null, Format.timecodeToFrame("00:01:00;01", df2997))
        assertEquals(1_800, Format.timecodeToFrame("00:01:00;02", df2997))
        assertEquals(17_982, Format.timecodeToFrame("00:10:00;00", df2997))

        // Non-existent dropped frames at 59.94 DF (00..03 on non-10th minutes)
        for (ff in 0..3) {
            assertEquals(null, Format.timecodeToFrame("00:01:00;0$ff", df5994))
        }
        assertEquals(3_600, Format.timecodeToFrame("00:01:00;04", df5994))
        assertEquals(35_964, Format.timecodeToFrame("00:10:00;00", df5994))
    }

    @Test fun relativeTime() {
        val now = Instant.parse("2026-10-09T12:00:00Z")
        assertEquals("just now", Format.relative("2026-10-09T11:59:30Z", now))
        assertEquals("1m ago", Format.relative("2026-10-09T11:59:10Z", now)) // never "0m ago"
        assertEquals("5m ago", Format.relative("2026-10-09T11:55:00Z", now))
        assertEquals("2h ago", Format.relative("2026-10-09T10:00:00Z", now))
        assertEquals("3d ago", Format.relative("2026-10-06T12:00:00Z", now))
        assertEquals("", Format.relative("not a date", now))
    }

    @Test fun clock() {
        assertEquals("0:05", Format.clock(5_000))
        assertEquals("1:25", Format.clock(85_000))
        assertEquals("1:00:00", Format.clock(3_600_000))
        assertEquals("0:00", Format.clock(-10))
    }

    @Test fun initials() {
        assertEquals("NL", Format.initials("Noa Lindqvist"))
        assertEquals("E", Format.initials("Emery"))
        assertEquals("JD", Format.initials("john.doe@example.com"))
        assertEquals("?", Format.initials(""))
    }

    @Test fun timeLeftRoundsUp() {
        val now = java.time.Instant.parse("2026-10-13T12:00:00Z")
        assertEquals("7d", Format.remaining("2026-10-20T11:59:30Z", now))
        assertEquals(7L, Format.daysLeft("2026-10-20T11:59:30Z", now))
        assertEquals("3h", Format.remaining("2026-10-13T14:10:00Z", now))
        assertEquals("5m", Format.remaining("2026-10-13T12:05:00Z", now))
        assertEquals(null, Format.remaining("2026-10-12T12:00:00Z", now))
    }

    @Test fun expiredMatchesRemaining() {
        val now = java.time.Instant.parse("2026-10-13T12:00:00Z")
        assertEquals(true, Format.expired("2026-10-12T12:00:00Z", now))
        assertEquals(false, Format.expired("2026-10-20T12:00:00Z", now))
        assertEquals(false, Format.expired(null, now))
        assertEquals(true, Format.expired("not a date", now))
    }

    @Test fun safeFileName() {
        assertEquals("clip.mov", Format.safeFileName("clip.mov"))
        assertEquals("_.._etc_passwd", Format.safeFileName("/../etc/passwd"))
        assertEquals("download", Format.safeFileName(".."))
        assertEquals("download", Format.safeFileName(null))
        assertEquals("a_b_c.txt", Format.safeFileName("a\\b\nc.txt"))
        assertEquals("evil_gpj.exe", Format.safeFileName("evil\u202Egpj.exe"))
        val long = Format.safeFileName("x".repeat(300) + ".mp4")
        assertEquals(120, long.length)
        assertEquals(true, long.endsWith(".mp4"))
    }
}
