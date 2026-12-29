package dev.finalish.core.media

import dev.finalish.core.model.Asset
import dev.finalish.core.model.MediaLink
import dev.finalish.core.model.MediaLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WaveformTest {

    @Test fun `stereo 16-bit captures peak on right channel when left is silent`() {
        // 8 stereo frames: left channel = 0, right channel = 16384 (0.5 amplitude).
        val frames = 8
        val buf = ByteBuffer.allocate(frames * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) {
            buf.putShort(0) // Left
            buf.putShort(16_384) // Right
        }
        buf.flip()

        val peaks = FloatArray(4)
        val ok = Waveform.accumulatePcmPeaks(
            buffer = buf, offset = 0, size = buf.limit(),
            encoding = Waveform.PCM_16BIT, channelCount = 2, sampleRate = 8,
            presentationTimeUs = 0L, durationUs = 1_000_000L, peaks = peaks,
        )
        assertTrue(ok)
        for (p in peaks) {
            assertEquals(0.5f, p, 0.001f)
        }
    }

    @Test fun `quad 16-bit captures peak on fourth channel`() {
        val frames = 4
        val buf = ByteBuffer.allocate(frames * 4 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) {
            buf.putShort(0)
            buf.putShort(0)
            buf.putShort(0)
            buf.putShort((-24_576).toShort()) // -0.75
        }
        buf.flip()

        val peaks = FloatArray(2)
        assertTrue(
            Waveform.accumulatePcmPeaks(
                buffer = buf, offset = 0, size = buf.limit(),
                encoding = Waveform.PCM_16BIT, channelCount = 4, sampleRate = 4,
                presentationTimeUs = 0L, durationUs = 1_000_000L, peaks = peaks,
            ),
        )
        assertEquals(0.75f, peaks[0], 0.001f)
        assertEquals(0.75f, peaks[1], 0.001f)
    }

    @Test fun `24-bit packed little-endian signed PCM decodes positive and negative peaks`() {
        // 2 mono frames: +4_194_304 (0x400000 -> +0.5) and -8_388_608 (0x800000 -> -1.0)
        val buf = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
        // +0x400000 LE: 00, 00, 40
        buf.put(0x00.toByte()).put(0x00.toByte()).put(0x40.toByte())
        // -0x800000 LE: 00, 00, 80
        buf.put(0x00.toByte()).put(0x00.toByte()).put(0x80.toByte())
        buf.flip()

        val peaks = FloatArray(2)
        assertTrue(
            Waveform.accumulatePcmPeaks(
                buffer = buf, offset = 0, size = buf.limit(),
                encoding = Waveform.PCM_24BIT_PACKED, channelCount = 1, sampleRate = 2,
                presentationTimeUs = 0L, durationUs = 1_000_000L, peaks = peaks,
            ),
        )
        assertEquals(0.5f, peaks[0], 0.0005f)
        assertEquals(1.0f, peaks[1], 0.0005f)
    }

    @Test fun `32-bit integer little-endian signed PCM decodes full scale including Int MIN_VALUE`() {
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(536_870_912) // +0.25
        buf.putInt(Int.MIN_VALUE) // -1.0 (must not overflow abs)
        buf.flip()

        val peaks = FloatArray(2)
        assertTrue(
            Waveform.accumulatePcmPeaks(
                buffer = buf, offset = 0, size = buf.limit(),
                encoding = Waveform.PCM_32BIT, channelCount = 1, sampleRate = 2,
                presentationTimeUs = 0L, durationUs = 1_000_000L, peaks = peaks,
            ),
        )
        assertEquals(0.25f, peaks[0], 0.0005f)
        assertEquals(1.0f, peaks[1], 0.0005f)
    }

    @Test fun `float PCM ignores NaN and clamps values above 1`() {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        buf.putFloat(Float.NaN)
        buf.putFloat(1.8f)
        buf.putFloat(-0.4f)
        buf.flip()

        val peaks = FloatArray(3)
        assertTrue(
            Waveform.accumulatePcmPeaks(
                buffer = buf, offset = 0, size = buf.limit(),
                encoding = Waveform.PCM_FLOAT, channelCount = 1, sampleRate = 3,
                presentationTimeUs = 0L, durationUs = 1_000_000L, peaks = peaks,
            ),
        )
        assertEquals(0f, peaks[0], 0.0001f)
        assertEquals(1f, peaks[1], 0.0001f)
        assertEquals(0.4f, peaks[2], 0.0001f)
    }

    @Test fun `single buffer distributes frames across multiple bins by sample timestamp`() {
        // 1 second audio at 10 Hz across 5 bins (2 frames per bin).
        // Put distinct amplitudes in bins 0..4 inside ONE single output buffer!
        val amplitudes = floatArrayOf(0.1f, 0.2f, 0.0f, 0.8f, 0.4f)
        val buf = ByteBuffer.allocate(10 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (a in amplitudes) {
            buf.putFloat(a)
            buf.putFloat(0f)
        }
        buf.flip()

        val peaks = FloatArray(5)
        assertTrue(
            Waveform.accumulatePcmPeaks(
                buffer = buf, offset = 0, size = buf.limit(),
                encoding = Waveform.PCM_FLOAT, channelCount = 1, sampleRate = 10,
                presentationTimeUs = 0L, durationUs = 1_000_000L, peaks = peaks,
            ),
        )
        assertEquals(0.1f, peaks[0], 0.001f)
        assertEquals(0.2f, peaks[1], 0.001f)
        assertEquals(0.0f, peaks[2], 0.001f) // silent bin stays silent (no artificial neighbor decay!)
        assertEquals(0.8f, peaks[3], 0.001f)
        assertEquals(0.4f, peaks[4], 0.001f)

        val norm = Waveform.normalizePeaks(peaks)
        assertEquals(0.04f, norm[2], 0.001f) // only normalized floor, not 0.6 * prev
        assertEquals(1.0f, norm[3], 0.001f)
        assertEquals(0.5f, norm[4], 0.001f)
    }

    @Test fun `unsupported PCM encoding returns false`() {
        val buf = ByteBuffer.allocate(8)
        assertFalse(
            Waveform.accumulatePcmPeaks(
                buffer = buf, offset = 0, size = 8,
                encoding = 999, channelCount = 1, sampleRate = 48_000,
                presentationTimeUs = 0L, durationUs = 1_000_000L, peaks = FloatArray(4),
            ),
        )
    }

    @Test fun `pickSource prefers offline file then efficient then highQuality then original`() {
        val tmp = File.createTempFile("wave", ".m4a")
        try {
            val full = Asset(
                id = "a1", name = "Mix.wav", mediaType = "audio/wav",
                mediaLinks = MediaLinks(
                    original = MediaLink(inlineUrl = "https://x/orig.wav"),
                    highQuality = MediaLink(url = "https://x/hq.m4a"),
                    efficient = MediaLink(url = "https://x/eff.m4a"),
                ),
            )
            assertEquals(tmp.absolutePath, Waveform.pickSource(full, offlinePath = tmp.absolutePath))
            assertEquals("https://x/eff.m4a", Waveform.pickSource(full, offlinePath = null))
            val noEff = full.copy(mediaLinks = full.mediaLinks!!.copy(efficient = null))
            assertEquals("https://x/hq.m4a", Waveform.pickSource(noEff))
            val origOnly = full.copy(mediaLinks = MediaLinks(original = MediaLink(inlineUrl = "https://x/orig.wav")))
            assertEquals("https://x/orig.wav", Waveform.pickSource(origOnly))
        } finally {
            tmp.delete()
        }
    }
}
