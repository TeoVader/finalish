package dev.finalish.core.media

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import dev.finalish.core.data.JsonCache
import dev.finalish.core.util.toHex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max

/**
 * The real waveform of an audio file: decodes the track and keeps the peak of each of [bins]
 * equal slices (0..1). Cached on disk per [cacheKey] (file id + version), so it's computed once.
 */
object Waveform {

    suspend fun peaks(context: Context, source: String, cacheKey: String, bins: Int = 160): FloatArray? = withContext(Dispatchers.IO) {
        val cache = File(context.cacheDir, "waveforms/${hash(cacheKey)}_$bins.bin")
        if (cache.length() == bins * 4L) {
            cache.setLastModified(System.currentTimeMillis())
            return@withContext runCatching {
                val buf = ByteBuffer.wrap(cache.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                FloatArray(bins) { buf.float }
            }.getOrNull()
        }
        val result = runCatching { decode(source, bins) }.getOrNull() ?: return@withContext null
        runCatching {
            val dir = cache.parentFile?.apply { mkdirs() }
            val buf = ByteBuffer.allocate(bins * 4).order(ByteOrder.LITTLE_ENDIAN)
            result.forEach { buf.putFloat(it) }
            cache.writeBytes(buf.array())
            if (dir != null) JsonCache.trimDir(dir, maxBytes = MAX_CACHE_BYTES)
        }
        result
    }

    private const val MAX_CACHE_BYTES = 100L * 1024 * 1024

    /** SHA-1 of the key, like JsonCache: hashCode() collides too easily for a cache file name. */
    private fun hash(key: String): String =
        MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).toHex()

    /** PCM sample encoding of the decoder's output; 16-bit unless the format says otherwise. */
    private fun pcmEncoding(format: MediaFormat): Int =
        if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        else AudioFormat.ENCODING_PCM_16BIT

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
            if (durationUs <= 0) return null
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            codec = MediaCodec.createDecoderByType(mime).apply { configure(format, null, null, 0); start() }

            val peaks = FloatArray(bins)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var encoding: Int? = null
            while (!outputDone) {
                kotlin.coroutines.coroutineContext.ensureActive()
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
                    encoding = pcmEncoding(codec.outputFormat)
                } else if (outIndex >= 0) {
                    if (encoding == null) encoding = pcmEncoding(codec.outputFormat)
                    // 24/32-bit integer PCM isn't read here: no waveform beats a wrong one.
                    if (encoding != AudioFormat.ENCODING_PCM_16BIT && encoding != AudioFormat.ENCODING_PCM_FLOAT) {
                        codec.releaseOutputBuffer(outIndex, false)
                        return null
                    }
                    if (info.size > 0) {
                        val out = codec.getOutputBuffer(outIndex)!!.order(ByteOrder.LITTLE_ENDIAN)
                        out.position(info.offset)
                        val float = encoding == AudioFormat.ENCODING_PCM_FLOAT
                        val floats = if (float) out.asFloatBuffer() else null
                        val shorts = if (float) null else out.asShortBuffer()
                        val n = if (float) info.size / 4 else info.size / 2
                        // Which slice this output buffer belongs to, by its presentation time.
                        val bin = ((info.presentationTimeUs.toDouble() / durationUs) * bins).toInt().coerceIn(0, bins - 1)
                        var peak = peaks[bin]
                        var i = 0
                        while (i < n) {
                            val v = if (floats != null) abs(floats.get(i)).coerceAtMost(1f) else abs(shorts!!.get(i).toInt()) / 32768f
                            if (v > peak) peak = v
                            i += 4 // every 4th sample is plenty for a peak meter
                        }
                        peaks[bin] = peak
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
            // Fill any gaps (very short buffers can skip a slice) and normalise to the loudest slice.
            for (b in 1 until bins) if (peaks[b] == 0f) peaks[b] = peaks[b - 1] * 0.6f
            val top = peaks.maxOrNull()?.takeIf { it > 0f } ?: return peaks
            return FloatArray(bins) { max(0.04f, peaks[it] / top) }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }
}
