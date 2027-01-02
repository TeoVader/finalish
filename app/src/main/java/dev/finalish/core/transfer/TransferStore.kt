package dev.finalish.core.transfer

import androidx.compose.runtime.Immutable
import dev.finalish.core.data.CommentDraft
import dev.finalish.core.model.MediaKind
import dev.finalish.core.network.AppJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File

enum class TransferState { Queued, Running, Done, Failed, Cancelled }

@Immutable
@Serializable
data class DownloadItem(
    val fileId: String,
    val accountId: String,
    val projectId: String = "",
    val name: String,
    val kind: MediaKind,
    val thumbnailPath: String? = null,
    val localPath: String? = null,
    val totalBytes: Long = 0,
    val doneBytes: Long = 0,
    val state: TransferState = TransferState.Queued,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    /** The WorkManager request now in charge of it; only that run may write its state. */
    val workId: String? = null,
) {
    val progress: Float get() = if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
}

@Immutable
@Serializable
data class UploadItem(
    val id: String,
    val accountId: String,
    val folderId: String,
    val folderName: String = "",
    val uri: String,
    val name: String,
    val mimeType: String,
    val totalBytes: Long,
    val doneBytes: Long = 0,
    val state: TransferState = TransferState.Queued,
    val error: String? = null,
    val remoteFileId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    /** Presigned part URLs of the file created on Frame.io, kept so an interrupted upload can resume. */
    val partUrls: List<dev.finalish.core.model.UploadUrl>? = null,
    val partsCreatedAt: Long? = null,
    val remoteMediaType: String? = null,
    /** Indexes of parts already accepted by storage. */
    val doneParts: List<Int> = emptyList(),
    /** Once uploaded, stack the file on top of this file or version stack ("As new version of…"). */
    val stackOntoId: String? = null,
    val stackOntoType: String? = null,
    /** A remote import ("Import from link"): Frame.io fetches this URL itself; nothing is sent from the phone. */
    val remoteSource: String? = null,
    /** Small preview kept when the private copy of a shared file is deleted (see TransferStore.dropStaged). */
    val thumbnailPath: String? = null,
    /** The WorkManager request now in charge of it; only that run may write its state. */
    val workId: String? = null,
    /** "Upload folder": the picked folder, whose read grant covers [uri] (no grant of its own). */
    val grantUri: String? = null,
) {
    val progress: Float get() = if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
    val resumable: Boolean get() = partUrls != null && doneParts.isNotEmpty()
}

/**
 * A "Download" into the phone's Download folder (one file, or a folder through
 * [FolderDownloadWorker]), listed in Transfers › Downloads. The files themselves belong to the
 * system DownloadManager: clearing an entry leaves them in place.
 */
@Immutable
@Serializable
data class DeviceDownload(
    val id: String,
    val accountId: String,
    val name: String,
    val folder: Boolean,
    val kind: MediaKind = MediaKind.Other,
    /** Where it lands, under the phone's Download folder (e.g. "Finalish/Brand film"). */
    val path: String,
    /** The file on Frame.io (one file only), to fetch a fresh link for a retry. */
    val fileId: String? = null,
    /** DownloadManager ids: the file's, or a folder's files now in flight. */
    val systemIds: List<Long> = emptyList(),
    val files: Int = 1,
    val saved: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    /** A folder's files that didn't make it, for "Retry". */
    val failedItems: List<PlannedDownload> = emptyList(),
    val totalBytes: Long = 0,
    val doneBytes: Long = 0,
    /** Bytes of a folder's files already saved (doneBytes adds the ones in flight). */
    val savedBytes: Long = 0,
    val state: TransferState = TransferState.Queued,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    /** A folder's saved job (its file name), which changes with every "Retry": only that run may write here. */
    val jobFile: String? = null,
) {
    val progress: Float get() = if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
    /** Files finished one way or another, for "12 of 40 files". */
    val finished: Int get() = saved + skipped + failed
}

@Immutable
@Serializable
data class PendingComment(
    val localId: String,
    val accountId: String,
    val fileId: String,
    val draft: CommentDraft,
    val createdAt: Long = System.currentTimeMillis(),
    /** When CommentSyncWorker last sent it; set before sending, so a lost answer can be detected. */
    val attemptedAt: Long? = null,
)

/**
 * A cancelled upload's half-made file on Frame.io, waiting for its check (see
 * TransferManager.cancelUpload): deleted once Frame.io says it is incomplete. Saved so the check
 * survives the app being killed or frozen; forgotten at sign-out, so the next session never acts
 * on it.
 */
@Immutable
@Serializable
data class PendingDiscard(
    val uploadId: String,
    val accountId: String,
    val remoteFileId: String,
    /** The [UploadItem.workId] the cancel left: the upload is untouched since while it still has it. */
    val token: String,
    /** Required: a default is not saved (encodeDefaults is off), and would read back as the time of reading. */
    val cancelledAt: Long,
)

/** Persistent, observable state of downloads, uploads and offline comments. */
class TransferStore(root: File, loadAsync: Boolean = false) {
    val offlineDir = File(root, "offline")
    private val downloadsFile = File(offlineDir, "downloads.json")
    private val uploadsFile = File(root, "uploads.json")
    private val pendingFile = File(root, "pending_comments.json")
    private val deviceFile = File(root, "device_downloads.json")
    private val stagingDir = File(root, "upload-staging")
    private val discardsFile = File(root, "pending_discards.json")

    /** Held while uploads and pending discards are cleared together, or a discard is added. */
    private val sessionLock = Any()
    private val loadLock = Any()
    private var clearedBeforeLoad = false
    private val ready = CompletableDeferred<Unit>()

    /** Suspends until the initial disk state has been loaded into memory. */
    suspend fun awaitLoaded() = ready.await()

    /** Private copy of a shared file an upload reads from (see TransferManager.stage). */
    fun stagedFile(uploadId: String): File = File(stagingDir.apply { mkdirs() }, uploadId)

    fun stagedThumb(uploadId: String): File = File(stagingDir.apply { mkdirs() }, "$uploadId.jpg")

    /** Deletes a finished upload's private copy; [keepThumb] leaves its preview for Transfers. */
    fun dropStaged(uploadId: String, keepThumb: Boolean = false) {
        File(stagingDir, uploadId).delete()
        if (!keepThumb) File(stagingDir, "$uploadId.jpg").delete()
    }

    private val _downloads = MutableStateFlow<List<DownloadItem>>(emptyList())
    val downloads: StateFlow<List<DownloadItem>> = _downloads.asStateFlow()

    private val _uploads = MutableStateFlow<List<UploadItem>>(emptyList())
    val uploads: StateFlow<List<UploadItem>> = _uploads.asStateFlow()

    private val _pending = MutableStateFlow<List<PendingComment>>(emptyList())
    val pendingComments: StateFlow<List<PendingComment>> = _pending.asStateFlow()

    // ---- Downloads ----------------------------------------------------------

    fun download(fileId: String): DownloadItem? = _downloads.value.firstOrNull { it.fileId == fileId }

    fun upsertDownload(item: DownloadItem) = mutateDownloads { list ->
        list.filterNot { it.fileId == item.fileId } + item
    }

    fun updateDownload(fileId: String, persist: Boolean = true, block: (DownloadItem) -> DownloadItem) {
        _downloads.update { list -> list.map { if (it.fileId == fileId) block(it) else it } }
        if (persist) write(downloadsFile)
    }

    fun removeDownload(fileId: String) {
        download(fileId)?.let { d ->
            d.localPath?.let { File(it).delete() }
            d.thumbnailPath?.let { File(it).delete() }
        }
        mutateDownloads { list -> list.filterNot { it.fileId == fileId } }
    }

    fun offlineBytes(): Long = offlineDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun mutateDownloads(block: (List<DownloadItem>) -> List<DownloadItem>) {
        _downloads.update(block)
        write(downloadsFile)
    }

    // ---- Downloads to the phone's Download folder -----------------------------

    private val _device = MutableStateFlow<List<DeviceDownload>>(emptyList())
    val deviceDownloads: StateFlow<List<DeviceDownload>> = _device.asStateFlow()

    fun deviceDownload(id: String): DeviceDownload? = _device.value.firstOrNull { it.id == id }

    fun upsertDeviceDownload(item: DeviceDownload) {
        _device.update { list -> list.filterNot { it.id == item.id } + item }
        write(deviceFile)
    }

    fun updateDeviceDownload(id: String, persist: Boolean = true, block: (DeviceDownload) -> DeviceDownload) {
        _device.update { list -> list.map { if (it.id == id) block(it) else it } }
        if (persist) write(deviceFile)
    }

    /** Forgets these finished, failed or cancelled entries (the files stay); active ones are kept. */
    fun clearDeviceDownloads(ids: Set<String>) {
        _device.update { list -> list.filterNot { it.id in ids && it.state != TransferState.Running && it.state != TransferState.Queued } }
        write(deviceFile)
    }

    // ---- Uploads -------------------------------------------------------------

    fun addUpload(item: UploadItem) {
        _uploads.update { it + item }
        write(uploadsFile)
    }

    /** Adds a batch of uploads with one state emission and one disk write. */
    fun addUploads(items: List<UploadItem>) {
        if (items.isEmpty()) return
        _uploads.update { it + items }
        write(uploadsFile)
    }

    fun upload(id: String): UploadItem? = _uploads.value.firstOrNull { it.id == id }

    fun updateUpload(id: String, persist: Boolean = true, block: (UploadItem) -> UploadItem) {
        _uploads.update { list -> list.map { if (it.id == id) block(it) else it } }
        if (persist) write(uploadsFile)
    }

    /**
     * Applies [block] to upload [id] only when [mine] holds for it, checked and changed in one
     * atomic step (no other writer can slip in between). True when it did.
     */
    fun updateUploadIf(id: String, persist: Boolean = true, mine: (UploadItem) -> Boolean, block: (UploadItem) -> UploadItem): Boolean {
        var applied = false
        _uploads.update { list ->
            applied = false
            list.map { if (it.id == id && mine(it)) block(it).also { applied = true } else it }
        }
        if (applied && persist) write(uploadsFile)
        return applied
    }

    /** Forgets these finished, failed or cancelled uploads; active ones are kept. */
    fun clearUploads(ids: Set<String>) {
        val cleared = _uploads.value.filter { it.id in ids && it.state != TransferState.Running && it.state != TransferState.Queued }
        cleared.forEach { dropStaged(it.id) }
        _uploads.update { list -> list.filterNot { u -> cleared.any { it.id == u.id } } }
        write(uploadsFile)
    }

    // ---- Cancelled uploads' files to check ------------------------------------

    private val _discards = MutableStateFlow<List<PendingDiscard>>(emptyList())

    fun pendingDiscards(): List<PendingDiscard> = _discards.value

    fun pendingDiscard(token: String): PendingDiscard? = _discards.value.firstOrNull { it.token == token }

    /**
     * Saves [discard], only while its upload is still listed as the cancel left it: checked and
     * added in one step with [clearAll], so a cancel landing during a sign-out never leaves an entry
     * for the next session. True when it did.
     */
    fun addDiscard(discard: PendingDiscard): Boolean = synchronized(sessionLock) {
        if (upload(discard.uploadId)?.workId != discard.token) return false
        _discards.update { list -> list.filterNot { it.token == discard.token } + discard }
        write(discardsFile)
        true
    }

    fun removeDiscard(token: String) {
        _discards.update { list -> list.filterNot { it.token == token } }
        write(discardsFile)
    }

    // ---- Offline comments ----------------------------------------------------

    fun addPending(comment: PendingComment) {
        _pending.update { it + comment }
        write(pendingFile)
    }

    /** Records a send attempt, saved before returning (call off the main thread): the send follows. */
    fun markPendingAttempted(localId: String, at: Long) {
        _pending.update { list -> list.map { if (it.localId == localId) it.copy(attemptedAt = at) else it } }
        writeNow(pendingFile, PendingComment.serializer(), _pending)
    }

    fun removePending(localId: String) {
        _pending.update { list -> list.filterNot { it.localId == localId } }
        write(pendingFile)
    }

    // ---- Sign-out ------------------------------------------------------------

    /**
     * Forgets every transfer and queued comment and deletes offline copies and staged files. Saved
     * before returning (call off the main thread): the end of the session is noted right after, and
     * the app killed in between must not read the previous session's uploads and discards back. A
     * save queued earlier can't bring them back either: it saves the lists as they are when it runs.
     */
    fun clearAll() {
        synchronized(loadLock) {
            clearedBeforeLoad = true
            _downloads.value = emptyList()
            synchronized(sessionLock) {
                _uploads.value = emptyList()
                _discards.value = emptyList()
            }
            _pending.value = emptyList()
            _device.value = emptyList()
        }
        // The discards first: they are what could delete a file on Frame.io.
        writeNow(discardsFile, PendingDiscard.serializer(), _discards)
        writeNow(uploadsFile, UploadItem.serializer(), _uploads)
        writeNow(pendingFile, PendingComment.serializer(), _pending)
        writeNow(deviceFile, DeviceDownload.serializer(), _device)
        writeNow(downloadsFile, DownloadItem.serializer(), _downloads)
        offlineDir.listFiles()?.forEach { if (it != downloadsFile) it.deleteRecursively() }
        stagingDir.deleteRecursively()
    }

    // ---- IO ------------------------------------------------------------------

    private fun <T> read(file: File, serializer: kotlinx.serialization.KSerializer<T>): List<T> =
        runCatching { AppJson.decodeFromString(ListSerializer(serializer), file.readText()) }.getOrDefault(emptyList())

    /** One background writer: callers (often the main thread, or a progress loop) never wait on disk. */
    private val writer = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    /** Files changed since their last save. */
    private val dirty = java.util.concurrent.ConcurrentHashMap.newKeySet<File>()
    private val flushQueued = java.util.concurrent.atomic.AtomicBoolean()

    init {
        if (loadAsync) {
            // Queued first on the single-threaded writer so any subsequent flush runs after load.
            writer.launch { loadFromDisk() }
        } else {
            loadFromDisk()
        }
    }

    private fun loadFromDisk() {
        try {
            offlineDir.mkdirs()
            val diskDownloads = read(downloadsFile, DownloadItem.serializer())
            val diskUploads = read(uploadsFile, UploadItem.serializer()).map {
                // Process death mid-transfer: WorkManager resumes them, show as queued. Imports stay
                // Running: their watcher only follows a running import.
                if (it.state == TransferState.Running && it.remoteSource == null) it.copy(state = TransferState.Queued) else it
            }
            val diskPending = read(pendingFile, PendingComment.serializer())
            val diskDevice = read(deviceFile, DeviceDownload.serializer())
            val diskDiscards = read(discardsFile, PendingDiscard.serializer())
            synchronized(loadLock) {
                if (!clearedBeforeLoad) {
                    _downloads.update { cur ->
                        if (cur.isEmpty()) diskDownloads
                        else diskDownloads.filterNot { d -> cur.any { it.fileId == d.fileId } } + cur
                    }
                    synchronized(sessionLock) {
                        _uploads.update { cur ->
                            if (cur.isEmpty()) diskUploads
                            else diskUploads.filterNot { u -> cur.any { it.id == u.id } } + cur
                        }
                        _discards.update { cur ->
                            if (cur.isEmpty()) diskDiscards
                            else diskDiscards.filterNot { d -> cur.any { it.token == d.token } } + cur
                        }
                    }
                    _pending.update { cur ->
                        if (cur.isEmpty()) diskPending
                        else diskPending.filterNot { p -> cur.any { it.localId == p.localId } } + cur
                    }
                    _device.update { cur ->
                        if (cur.isEmpty()) diskDevice
                        else diskDevice.filterNot { d -> cur.any { it.id == d.id } } + cur
                    }
                }
            }
        } finally {
            ready.complete(Unit)
        }
    }

    /** Test hook: called on the writer right after [file] is saved. */
    @androidx.annotation.VisibleForTesting
    internal var onSaved: (File) -> Unit = {}

    /**
     * Saves [file] soon. Changes that pile up while a save is pending collapse into that one save,
     * and every pending file is saved by one [flush], in a fixed order.
     */
    private fun write(file: File) {
        dirty += file
        if (flushQueued.compareAndSet(false, true)) writer.launch { flush() }
    }

    /**
     * Saves every changed file, the uploads before the pending discards: a discard on disk must
     * never be ahead of the cancel that made it (a cancel marks the upload first, then adds its
     * discard). The discards are read before the uploads, so the uploads saved include the cancel
     * of every discard saved. Under the same lock as [writeNow] (see [clearAll]).
     */
    @Synchronized
    private fun flush() {
        // Cleared before reading the states, so a change made from here on schedules another save.
        flushQueued.set(false)
        val discards = if (dirty.remove(discardsFile)) _discards.value else null
        if (dirty.remove(uploadsFile) || discards != null) save(uploadsFile, UploadItem.serializer(), _uploads.value)
        discards?.let { save(discardsFile, PendingDiscard.serializer(), it) }
        if (dirty.remove(pendingFile)) save(pendingFile, PendingComment.serializer(), _pending.value)
        if (dirty.remove(deviceFile)) save(deviceFile, DeviceDownload.serializer(), _device.value)
        if (dirty.remove(downloadsFile)) save(downloadsFile, DownloadItem.serializer(), _downloads.value)
    }

    @Synchronized
    private fun <T> writeNow(file: File, serializer: kotlinx.serialization.KSerializer<T>, state: StateFlow<List<T>>) {
        // Read the state under the lock, so a slower writer can't save an older list over a newer one.
        save(file, serializer, state.value)
    }

    private fun <T> save(file: File, serializer: kotlinx.serialization.KSerializer<T>, value: List<T>) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(AppJson.encodeToString(ListSerializer(serializer), value))
            tmp.renameTo(file)
        }
        onSaved(file)
    }
}
