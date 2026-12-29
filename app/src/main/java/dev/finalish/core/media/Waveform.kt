package dev.finalish.core.media

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import dev.finalish.core.data.JsonCache
import dev.finalish.core.model.Asset
import dev.finalish.core.util.toHex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.max

/**
 * The real waveform of an audio file: decodes the track and keeps the peak of each of [bins]
 * equal slices (0..1). Supports 16-bit, 24-bit packed, 32-bit integer and 32-bit float PCM across
 * all channels, distributes each audio frame to its exact bin, and uses seek-sampling on tracks
 * longer than 3 minutes. Cached on disk per [cacheKey] (file id + version), so it's computed once.
 */
object Waveform {

    /** AOSP AudioFormat PCM encoding values (defined here so 24/32-bit work on minSdk 26 and JVM tests). */
    internal const val PCM_16BIT = 2
    internal const val PCM_FLOAT = 4
    internal const val PCM_24BIT_PACKED = 21
    internal const val PCM_32BIT = 22

    private const val MAX_CACHE_BYTES = 100L * 1024 * 1024
    internal const val LONG_TRACK_THRESHOLD_US = 3L * 60L * 1_000_000L
    private const val SEEK_MAX_INPUT_PACKETS = 6
    private const val SEEK_MAX_OUTPUT_BUFFERS = 4
    private const val SEEK_MAX_ITERATIONS = 48
    private const val SEEK_WINDOW_US = 100_000L
    private const val MIN_PEAK_FLOOR = 0.04f

    /**
     * Picks the lightest local or compressed source to decode a waveform from: an existing offline
     * file first, then Frame.io's compressed AAC proxies (`efficient` / `highQuality`), falling
     * back to `original` only when no proxy exists.
     */
    internal fun pickSource(file: Asset, offlinePath: String? = null): String? {
        if (!offlinePath.isNullOrBlank() && File(offlinePath).exists()) return offlinePath
        val links = file.media.mediaLinks ?: return null
        return links.efficient?.streamUrl
            ?: links.highQuality?.streamUrl
            ?: links.original?.inlineUrl
            ?: links.original?.downloadUrl
    }

    suspend fun peaks(context: Context, source: String, cacheKey: String, bins: Int = 160): FloatArray? = withContext(Dispatchers.IO) {
        val cache = File(context.cacheDir, "waveforms/${hash(cacheKey)}_${bins}_v2.bin")
        if (cache.length() == bins * 4L) {
            cache.setLastModified(System.currentTimeMillis())
            return@withContext runCatching {
                val buf = ByteBuffer.wrap(cache.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                FloatArray(bins) { buf.float }
            }.getOrNull()
        }
        val result = dev.finalish.core.util.runCatchingCancellable { decode(source, bins) }.getOrNull() ?: return@withContext null
        runCatching {
            val dir = cache.parentFile?.apply { mkdirs() }
            val buf = ByteBuffer.allocate(bins * 4).order(ByteOrder.LITTLE_ENDIAN)
            result.forEach { buf.putFloat(it) }
            cache.writeBytes(buf.array())
            if (dir != null) JsonCache.trimDir(dir, maxBytes = MAX_CACHE_BYTES)
        }
        result
    }

    /** SHA-1 of the key, like JsonCache: hashCode() collides too easily for a cache file name. */
    private fun hash(key: String): String =
        MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).toHex()

    /** PCM sample encoding of the decoder's output; 16-bit unless the format says otherwise. */
    private fun pcmEncoding(format: MediaFormat): Int =
        if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        else PCM_16BIT

    private fun channelCount(format: MediaFormat, fallback: Int): Int =
        if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
        else fallback.coerceAtLeast(1)

    private fun sampleRate(format: MediaFormat, fallback: Int): Int =
        if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
        else fallback.coerceAtLeast(1)

    internal fun bytesPerSample(encoding: Int): Int? = when (encoding) {
        PCM_16BIT -> 2
        PCM_24BIT_PACKED -> 3
        PCM_32BIT, PCM_FLOAT -> 4
        else -> null
    }

    /**
     * Reads interleaved PCM samples from [buffer] at [offset]..[offset]+[size] and updates [peaks]
     * with the maximum amplitude across **all channels** of each sampled frame.
     *
     * When [fixedBin] is null, each audio frame is mapped to its own bin via
     * `presentationTimeUs + frameIdx * 1_000_000L / sampleRate`. When [fixedBin] is non-null
     * (seek-sampling mode), all frames in the buffer contribute to that single bin.
     *
     * Returns false if [encoding] is unsupported.
     */
    internal fun accumulatePcmPeaks(
        buffer: ByteBuffer,
        offset: Int,
        size: Int,
        encoding: Int,
        channelCount: Int,
        sampleRate: Int,
        presentationTimeUs: Long,
        durationUs: Long,
        peaks: FloatArray,
        fixedBin: Int? = null,
        frameStep: Int = -1,
    ): Boolean {
        val bps = bytesPerSample(encoding) ?: return false
        if (size <= 0 || peaks.isEmpty() || durationUs <= 0L) return true
        val channels = channelCount.coerceAtLeast(1)
        val sr = sampleRate.coerceAtLeast(1)
        val bytesPerFrame = bps * channels
        val frameCount = size / bytesPerFrame
        if (frameCount <= 0) return true
        val step = if (frameStep > 0) frameStep else if (frameCount >= 256) 4 else 1
        val bins = peaks.size
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)

        var frameIdx = 0
        while (frameIdx < frameCount) {
            val framePos = offset + frameIdx * bytesPerFrame
            var framePeak = 0f
            for (ch in 0 until channels) {
                val samplePos = framePos + ch * bps
                val amp = readSampleAmplitude(dup, samplePos, encoding)
                if (amp > framePeak) framePeak = amp
            }
            val bin = fixedBin ?: run {
                val timeUs = presentationTimeUs + (frameIdx.toDouble() * 1_000_000.0) / sr
                ((timeUs / durationUs) * bins).toInt().coerceIn(0, bins - 1)
            }
            if (framePeak > peaks[bin]) peaks[bin] = framePeak
            frameIdx += step
        }
        return true
    }

    /** Normalized absolute sample amplitude in 0..1 at [pos] in a little-endian buffer. */
    internal fun readSampleAmplitude(buf: ByteBuffer, pos: Int, encoding: Int): Float = when (encoding) {
        PCM_16BIT -> abs(buf.getShort(pos).toInt()) / 32_768f
        PCM_24BIT_PACKED -> {
            val b0 = buf.get(pos).toInt() and 0xFF
            val b1 = buf.get(pos + 1).toInt() and 0xFF
            val b2 = buf.get(pos + 2).toInt() // sign-extended
            val signed = b0 or (b1 shl 8) or (b2 shl 16)
            abs(signed) / 8_388_608f
        }
        PCM_32BIT -> {
            val signed = buf.getInt(pos)
            (abs(signed.toLong()) / 2_147_483_648.0).toFloat()
        }
        PCM_FLOAT -> {
            val v = buf.getFloat(pos)
            if (v.isFinite()) abs(v).coerceAtMost(1f) else 0f
        }
        else -> 0f
    }

    /** Normalizes [peaks] to the loudest bin with a subtle visual floor (no artificial neighbor decay). */
    internal fun normalizePeaks(peaks: FloatArray): FloatArray {
        val top = peaks.maxOrNull()?.takeIf { it > 0f } ?: return FloatArray(peaks.size) { MIN_PEAK_FLOOR }
        return FloatArray(peaks.size) { max(MIN_PEAK_FLOOR, peaks[it] / top) }
    }

    private suspend fun decode(source: String, bins: Int): FloatArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(source)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else return null
            if (durationUs <= 0L) return null
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val trackChannels = channelCount(format, 1)
            val trackSampleRate = sampleRate(format, 48_000)
            codec = MediaCodec.createDecoderByType(mime).apply { configure(format, null, null, 0); start() }

            val peaks = if (durationUs > LONG_TRACK_THRESHOLD_US) {
                decodeSeekSampled(extractor, codec, durationUs, bins, trackChannels, trackSampleRate)
            } else {
                decodeSequential(extractor, codec, durationUs, bins, trackChannels, trackSampleRate)
            } ?: return null
            return normalizePeaks(peaks)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    private suspend fun decodeSequential(
        extractor: MediaExtractor,
        codec: MediaCodec,
        durationUs: Long,
        bins: Int,
        initialChannels: Int,
        initialSampleRate: Int,
    ): FloatArray? {
        val peaks = FloatArray(bins)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var encoding: Int? = null
        var channels = initialChannels
        var sr = initialSampleRate

        while (!outputDone) {
            coroutineContext.ensureActive()
            if (!inputDone) {
                val inIndex = codec.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val buf = codec.getInputBuffer(inIndex)!!
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIndex = codec.dequeueOutputBuffer(info, 10_000)
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val outFmt = codec.outputFormat
                encoding = pcmEncoding(outFmt)
                channels = channelCount(outFmt, channels)
                sr = sampleRate(outFmt, sr)
            } else if (outIndex >= 0) {
                if (encoding == null) {
                    val outFmt = codec.outputFormat
                    encoding = pcmEncoding(outFmt)
                    channels = channelCount(outFmt, channels)
                    sr = sampleRate(outFmt, sr)
                }
                if (bytesPerSample(encoding) == null) {
                    codec.releaseOutputBuffer(outIndex, false)
                    return null
                }
                if (info.size > 0) {
                    val out = codec.getOutputBuffer(outIndex)!!
                    accumulatePcmPeaks(
                        buffer = out,
                        offset = info.offset,
                        size = info.size,
                        encoding = encoding,
                        channelCount = channels,
                        sampleRate = sr,
                        presentationTimeUs = info.presentationTimeUs,
                        durationUs = durationUs,
                        peaks = peaks,
                    )
                }
                codec.releaseOutputBuffer(outIndex, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }
        }
        return peaks
    }

    /**
     * Long-track path (> 3 min): seeks to each bin's timestamp and decodes only a short burst of
     * packets instead of decoding the entire audio file.
     */
    private suspend fun decodeSeekSampled(
        extractor: MediaExtractor,
        codec: MediaCodec,
        durationUs: Long,
        bins: Int,
        initialChannels: Int,
        initialSampleRate: Int,
    ): FloatArray? {
        val peaks = FloatArray(bins)
        val info = MediaCodec.BufferInfo()
        var encoding: Int? = null
        var channels = initialChannels
        var sr = initialSampleRate

        for (bin in 0 until bins) {
            coroutineContext.ensureActive()
            val targetUs = ((bin.toDouble() / bins) * durationUs).toLong()
            extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            codec.flush()

            var packetsQueued = 0
            var inputDone = false
            var outputsRead = 0
            var firstOutPts = Long.MIN_VALUE
            var iterations = 0

            while (outputsRead < SEEK_MAX_OUTPUT_BUFFERS && iterations++ < SEEK_MAX_ITERATIONS) {
                coroutineContext.ensureActive()
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(5_000)
                    if (inIndex >= 0) {
                        val buf = codec.getInputBuffer(inIndex)!!
                        val size = if (packetsQueued < SEEK_MAX_INPUT_PACKETS) extractor.readSampleData(buf, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                            packetsQueued++
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 5_000)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFmt = codec.outputFormat
                    encoding = pcmEncoding(outFmt)
                    channels = channelCount(outFmt, channels)
                    sr = sampleRate(outFmt, sr)
                } else if (outIndex >= 0) {
                    if (encoding == null) {
                        val outFmt = codec.outputFormat
                        encoding = pcmEncoding(outFmt)
                        channels = channelCount(outFmt, channels)
                        sr = sampleRate(outFmt, sr)
                    }
                    if (bytesPerSample(encoding) == null) {
                        codec.releaseOutputBuffer(outIndex, false)
                        return null
                    }
                    if (info.size > 0) {
                        if (firstOutPts == Long.MIN_VALUE) firstOutPts = info.presentationTimeUs
                        val out = codec.getOutputBuffer(outIndex)!!
                        accumulatePcmPeaks(
                            buffer = out,
                            offset = info.offset,
                            size = info.size,
                            encoding = encoding,
                            channelCount = channels,
                            sampleRate = sr,
                            presentationTimeUs = info.presentationTimeUs,
                            durationUs = durationUs,
                            peaks = peaks,
                            fixedBin = bin,
                        )
                        outputsRead++
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    if (firstOutPts != Long.MIN_VALUE && info.presentationTimeUs - firstOutPts >= SEEK_WINDOW_US) break
                }
            }
        }
        return peaks
    }
}
