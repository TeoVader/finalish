package dev.finalish.core.data

import android.util.LruCache
import dev.finalish.core.network.AppJson
import dev.finalish.core.util.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Two-level (memory + disk) cache of API responses. Screens render the cached copy
 * instantly and then revalidate in the background, which is what makes navigation
 * feel immediate even on slow connections — and gives a read-only offline mode.
 *
 * Signed media links stay in memory: the disk copy goes through [DiskScrub], so a value read back
 * from disk knows which links exist but holds none, and screens fetch fresh ones (or show cached
 * images by their stable keys when offline).
 *
 * Both levels are bounded: memory by the entries' JSON size, disk by [MAX_DISK_BYTES] and
 * [MAX_AGE_MS] (keys that include `updatedAt` leave old files behind), trimmed on the first
 * write of a session and every [TRIM_EVERY] writes after.
 */
class JsonCache(private val root: File) {
    private val dir = File(root, "api").apply { mkdirs() }
    private val memory = object : LruCache<String, Entry>(MAX_MEMORY_CHARS) {
        override fun sizeOf(key: String, value: Entry) = value.size
    }
    private val writes = AtomicInteger()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clearEpoch = AtomicLong(0L)
    private val keyGen = ConcurrentHashMap<String, AtomicLong>()
    private val pendingDeletes = ConcurrentHashMap<String, Long>()
    private val fileLocks = Array(16) { Any() }

    /** Test hook invoked right before committing a scrubbed disk write under the stripe lock. */
    internal var onBeforeDiskCommit: (() -> Unit)? = null

    private fun bumpGen(h: String): Long = keyGen.computeIfAbsent(h) { AtomicLong() }.incrementAndGet()
    private fun currentGen(h: String): Long = keyGen[h]?.get() ?: 0L
    private fun lockFor(h: String): Any = fileLocks[(h.hashCode() and 0x7FFFFFFF) % fileLocks.size]

    /** Acquires all stripe locks in fixed index order (no deadlock) to serialize [clear] with per-key ops. */
    private fun withAllLocks(index: Int = 0, block: () -> Unit) {
        if (index == fileLocks.size) block()
        else synchronized(fileLocks[index]) { withAllLocks(index + 1, block) }
    }

    /** A decoded value and its weight: JSON length plus a fixed overhead, so tiny entries count too. */
    private class Entry(val value: Any, val size: Int)

    @Suppress("UNCHECKED_CAST")
    fun <T> peek(key: String): T? = memory.get(key)?.value as T?

    suspend fun <T> get(key: String, serializer: KSerializer<T>): T? {
        peek<T>(key)?.let { return it }
        val h = hash(key)
        val epoch: Long
        val gen: Long
        synchronized(lockFor(h)) {
            peek<T>(key)?.let { return it }
            if (pendingDeletes.containsKey(h)) return null
            epoch = clearEpoch.get()
            gen = currentGen(h)
        }
        return withContext(Dispatchers.IO) {
            val f = File(dir, "$h.json")
            if (!f.exists()) return@withContext null
            val loaded = runCatching {
                val json = f.readText()
                AppJson.decodeFromString(serializer, json) to json.length
            }.getOrNull() ?: return@withContext null
            val (value, length) = loaded
            synchronized(lockFor(h)) {
                if (clearEpoch.get() != epoch || pendingDeletes.containsKey(h)) return@withContext null
                if (currentGen(h) != gen) return@withContext peek<T>(key)
                remember(key, value, length)
                // Read again: the age cap and the oldest-first trim spare it.
                runCatching { f.setLastModified(System.currentTimeMillis()) }
            }
            value
        }
    }

    suspend fun <T> put(key: String, serializer: KSerializer<T>, value: T) {
        currentCoroutineContext().ensureActive()
        val h = hash(key)
        val epoch: Long
        val gen: Long
        synchronized(lockFor(h)) {
            epoch = clearEpoch.get()
            gen = bumpGen(h)
            pendingDeletes.remove(h)
            // Update memory immediately so concurrent readers see the fresh value before disk scrub/write.
            remember(key, value, 0)
        }
        withContext(Dispatchers.IO) {
            var tmp: File? = null
            try {
                // Memory keeps the value with its signed links; the disk gets none.
                val json = DiskScrub.scrub(AppJson.encodeToJsonElement(serializer, value)).toString()
                if (clearEpoch.get() != epoch || currentGen(h) != gen) return@withContext
                // A temp file of its own: two writes of the same key never share one.
                val createdTmp = File.createTempFile(h, ".tmp", dir)
                tmp = createdTmp
                createdTmp.writeText(json)
                onBeforeDiskCommit?.invoke()
                synchronized(lockFor(h)) {
                    if (clearEpoch.get() == epoch && currentGen(h) == gen) {
                        remember(key, value, json.length)
                        if (!createdTmp.renameTo(File(dir, "$h.json"))) createdTmp.delete()
                    } else {
                        createdTmp.delete()
                    }
                }
                tmp = null
            } catch (e: CancellationException) {
                tmp?.delete()
                throw e
            } catch (_: Throwable) {
                tmp?.delete()
            }
            if (writes.getAndIncrement() % TRIM_EVERY == 0) trimDir(dir)
        }
    }

    private fun remember(key: String, value: Any?, jsonLength: Int) {
        memory.put(key, Entry(value as Any, jsonLength + ENTRY_OVERHEAD))
    }

    fun invalidate(key: String) {
        val h = hash(key)
        val epoch: Long
        val gen: Long
        synchronized(lockFor(h)) {
            epoch = clearEpoch.get()
            gen = bumpGen(h)
            pendingDeletes[h] = gen
            memory.remove(key)
        }
        ioScope.launch {
            synchronized(lockFor(h)) {
                if (clearEpoch.get() == epoch && currentGen(h) == gen) {
                    runCatching { File(dir, "$h.json").delete() }
                    pendingDeletes.remove(h, gen)
                }
            }
        }
    }

    fun clear() {
        withAllLocks {
            clearEpoch.incrementAndGet()
            memory.evictAll()
            pendingDeletes.clear()
            // Nothing old is left to scrub.
            runCatching { File(root, LEGACY_SCRUBBED_MARKER).createNewFile() }
            dir.listFiles()?.forEach { it.delete() }
        }
    }

    /**
     * Removes the signed links that versions before this one wrote to disk: each entry is rewritten
     * through [DiskScrub], and old previews whose thumbnails were bare links are deleted. Runs once
     * (a marker file next to the folder records it), off the main thread. An entry rewritten in the
     * meantime by [put] is already clean and left as it is.
     */
    fun scrubLegacyFiles() {
        val marker = File(root, LEGACY_SCRUBBED_MARKER)
        if (marker.exists()) return
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
            runCatching {
                val modified = f.lastModified()
                val element = runCatching { AppJson.parseToJsonElement(f.readText()) }.getOrNull()
                if (element == null || DiskScrub.isLegacyPreview(element)) {
                    f.delete()
                    return@runCatching
                }
                val clean = DiskScrub.scrub(element)
                if (clean == element) return@runCatching
                // createTempFile wants a prefix of 3 characters or more.
                val tmp = File.createTempFile("scrub-${f.nameWithoutExtension}", ".tmp", dir)
                tmp.writeText(clean.toString())
                // Keeps its age for the trim, unless a put wrote the file since it was read.
                tmp.setLastModified(modified)
                val replaced = f.lastModified() == modified && runCatching {
                    java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                }.isSuccess
                if (!replaced) tmp.delete()
            }
        }
        // Whatever was left (an unreadable file) is gone or clean: don't scan again.
        runCatching { marker.createNewFile() }
    }

    fun sizeBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0

    private fun hash(key: String): String =
        MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).toHex()

    companion object {
        /** ~16 MB of JSON decoded in memory: room for a few very large folders. */
        const val MAX_MEMORY_CHARS = 16 * 1024 * 1024
        const val ENTRY_OVERHEAD = 512
        const val MAX_DISK_BYTES = 50L * 1024 * 1024
        const val MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
        const val TRIM_EVERY = 200

        /**
         * Next to the cache folder (not in it, so the trim never removes it). Renamed whenever
         * [DiskScrub] learns to drop more, so files written before are scrubbed again (the
         * project and avatar images came after the media links).
         */
        private const val LEGACY_SCRUBBED_MARKER = "api.links-scrubbed.2"

        /** Leftover temp files older than this come from a write that never finished. */
        private const val STALE_TMP_MS = 60L * 60 * 1000

        /**
         * Deletes files not written or read for [maxAgeMs] (and abandoned temp files), then the
         * least recently used ones until the folder fits in [maxBytes].
         */
        internal fun trimDir(
            dir: File,
            maxBytes: Long = MAX_DISK_BYTES,
            maxAgeMs: Long = MAX_AGE_MS,
            now: Long = System.currentTimeMillis(),
        ) {
            val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
                .map { Triple(it, it.lastModified(), it.length()) }
                .sortedBy { it.second }
            var total = files.sumOf { it.third }
            for ((f, modified, length) in files) {
                val tmp = f.name.endsWith(".tmp")
                val stale = now - modified > if (tmp) STALE_TMP_MS else maxAgeMs
                // A recent temp file may be a write in progress: only age removes it.
                if ((stale || (total > maxBytes && !tmp)) && f.delete()) total -= length
            }
        }
    }
}
