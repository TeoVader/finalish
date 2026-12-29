package dev.finalish.ui.viewer

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Instant thumbnails while scrubbing. Frame.io's scrub-sheet layout isn't exposed
 * publicly, so we fetch the tiny 180p rendition lazily (only after playback is ready
 * or on the first scrub drag) and decode RGB_565 frames locally into a KB-bounded cache.
 */
class ScrubPreviewer(private val http: OkHttpClient, private val cacheDir: File) {

    private val mutex = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)
    private var retriever: MediaMetadataRetriever? = null
    @Volatile
    private var preparedFor: String? = null

    private class CachedFrame(val image: ImageBitmap, val sizeKb: Int)

    private val frames = object : LruCache<Long, CachedFrame>(MAX_CACHE_KB) {
        override fun sizeOf(key: Long, value: CachedFrame): Int = value.sizeKb
    }

    /** Keyframe thumbnails spread over the whole clip, decoded lazily for instant lookups. */
    private val ladder = java.util.concurrent.ConcurrentSkipListMap<Long, ImageBitmap>()

    val isReady: Boolean get() = retriever != null

    suspend fun prepare(fileId: String, url: String?, localPath: String? = null) = withContext(Dispatchers.IO) {
        if (closed.get() || preparedFor == fileId) return@withContext
        val localFile = localPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        if (localFile == null && url == null) return@withContext
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (closed.get() || preparedFor == fileId) return@withContext
            release()
            preparedFor = fileId
            runCatching {
                val sourceFile = if (localFile != null) {
                    localFile
                } else {
                    val dir = File(cacheDir, "scrub").apply { mkdirs() }
                    val target = File(dir, "$fileId.mp4")
                    if (!target.exists() || target.length() == 0L) {
                        val tmp = File(dir, "$fileId.part")
                        try {
                            http.newCall(Request.Builder().url(url!!).build()).execute().use { r ->
                                if (!r.isSuccessful) error("HTTP ${r.code}")
                                r.body.byteStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                            }
                            if (!tmp.renameTo(target)) error("Could not save scrub proxy")
                        } finally {
                            tmp.delete()
                        }
                    } else {
                        target.setLastModified(System.currentTimeMillis())
                    }
                    trimCache(dir, keep = target)
                    target
                }
                retriever = MediaMetadataRetriever().apply { setDataSource(sourceFile.absolutePath) }
            }.onFailure {
                if (localFile == null) File(File(cacheDir, "scrub"), "$fileId.mp4").delete()
                preparedFor = null
            }
        }
        warmUp(fileId)
    }

    /**
     * Decodes up to [WARMUP_SLOTS] keyframes across the clip, coarse to fine (every 8th slot first,
     * then the gaps), so a drag anywhere finds a nearby thumbnail straight away. Sync frames are
     * cheap to decode; the mutex is taken per frame so live requests interleave.
     */
    private suspend fun warmUp(fileId: String) {
        val duration = mutex.withLock {
            if (closed.get() || preparedFor != fileId) return
            retriever?.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } ?: return
        if (duration <= 0L) return
        val step = (duration / WARMUP_SLOTS).coerceAtLeast(250L)
        for (i in WARMUP_ORDER) {
            currentCoroutineContext().ensureActive()
            if (closed.get() || preparedFor != fileId) return
            val t = (i * step).coerceAtMost(duration - 1)
            if (ladder.containsKey(t)) continue
            val frame = mutex.withLock {
                currentCoroutineContext().ensureActive()
                if (closed.get() || preparedFor != fileId) return
                val r = retriever ?: return
                runCatching { decode(r, t * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 240) }.getOrNull()
            }
            if (frame != null && !closed.get() && preparedFor == fileId) {
                ladder[t] = frame.image
            }
        }
    }

    /** Best thumbnail already in memory for [ms] — never blocks, for the first frame of a drag. */
    fun nearest(ms: Long): ImageBitmap? {
        frames.get(ms / 100)?.let { return it.image }
        val lo = ladder.floorEntry(ms)
        val hi = ladder.ceilingEntry(ms)
        return when {
            lo == null -> hi?.value
            hi == null -> lo.value
            else -> if (ms - lo.key <= hi.key - ms) lo.value else hi.value
        }
    }

    private fun decode(r: MediaMetadataRetriever, us: Long, option: Int, size: Int): CachedFrame? {
        val raw: Bitmap = (
            if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(us, option, size, size)
            else r.getFrameAtTime(us, option)
            ) ?: return null
        val bmp = toRgb565(raw)
        val kb = (bmp.allocationByteCount / 1024).coerceAtLeast(1)
        return CachedFrame(bmp.asImageBitmap(), kb)
    }

    private fun toRgb565(src: Bitmap): Bitmap {
        if (src.config == Bitmap.Config.RGB_565) return src
        val converted = runCatching { src.copy(Bitmap.Config.RGB_565, false) }.getOrNull() ?: return src
        src.recycle()
        return converted
    }

    /** Frame nearest to [ms], quantised to 100 ms so repeated drags hit the cache. */
    suspend fun frameAt(ms: Long): ImageBitmap? {
        if (closed.get()) return null
        val key = ms / 100
        frames.get(key)?.let { return it.image }
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                if (closed.get()) return@withLock null
                val r = retriever ?: return@withLock null
                runCatching {
                    decode(r, key * 100_000, MediaMetadataRetriever.OPTION_CLOSEST, 320)?.also { frames.put(key, it) }?.image
                }.getOrNull()
            }
        }
    }

    /**
     * For the owner going away: marks closed so any warm-up loop stops promptly, waits for a
     * native decode in progress under the mutex, frees the retriever and shuts down the scope.
     */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        preparedFor = null
        cleanupScope.launch {
            try {
                mutex.withLock { release() }
            } finally {
                cleanupScope.cancel()
            }
        }
    }

    private fun release() {
        runCatching { retriever?.release() }
        retriever = null
        frames.evictAll()
        ladder.clear()
    }

    /** Keep the scrub cache small: only the most recent few files. */
    internal fun trimCache(dir: File, keep: File? = null) {
        dir.listFiles()?.filter { it != keep && it.extension == "mp4" }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(MAX_DISK_FILES)
            ?.forEach { it.delete() }
    }

    companion object {
        internal const val MAX_CACHE_KB = 10 * 1024
        internal const val WARMUP_SLOTS = 40
        private const val MAX_DISK_FILES = 8
        private val WARMUP_ORDER = listOf(8, 4, 2, 1)
            .flatMap { stride -> (0 until WARMUP_SLOTS step stride).toList() }
            .distinct()
    }
}
