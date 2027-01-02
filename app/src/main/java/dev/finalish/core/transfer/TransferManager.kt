package dev.finalish.core.transfer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import dev.finalish.R
import dev.finalish.core.data.CommentDraft
import dev.finalish.core.data.SettingsStore
import dev.finalish.core.model.Asset
import dev.finalish.core.network.userMessage
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

class TransferManager(
    private val context: Context,
    private val store: TransferStore,
    private val settings: SettingsStore,
    private val scope: kotlinx.coroutines.CoroutineScope,
    /** WorkManager, looked up when used (tests: one that fails, see [signOut]). */
    private val workManager: () -> WorkManager = { WorkManager.getInstance(context) },
) {
    private val wm get() = workManager()

    /** Picked folders waiting for the "Upload folder" confirmation: their grants stay until then. Before init, which reads it. */
    private val heldFolders = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // The saved settings, not the defaults [SettingsStore.settings] starts from right after launch.
    private suspend fun constraints() = Constraints.Builder()
        .setRequiredNetworkType(if (settings.current().cellularTransfers) NetworkType.CONNECTED else NetworkType.UNMETERED)
        .build()

    /**
     * Fires when a transfer starts and notifications aren't allowed yet, so the UI can
     * ask for the permission in context (instead of on first launch).
     */
    val notificationPermissionNeeded = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var askedForNotifications = false

    private fun askForNotificationsIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT < 33 || askedForNotifications) return
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            askedForNotifications = true
            notificationPermissionNeeded.tryEmit(Unit)
        }
    }

    init {
        // Read grants are only taken for uploads (see upload); there are at most 512 per app.
        // Give each back once no listed upload still needs it: done, or cleared from Transfers.
        // Failed and cancelled ones keep theirs while listed, as they can be retried.
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            store.awaitLoaded()
            store.uploads
                .map { list -> list.filter { it.state != TransferState.Done }.flatMap { listOfNotNull(it.uri, it.grantUri) }.toSet() }
                .distinctUntilChanged()
                .collect { releaseUnusedGrants() }
        }
    }

    private fun releaseUnusedGrants() {
        val resolver = context.contentResolver
        val held = runCatching { resolver.persistedUriPermissions }.getOrDefault(emptyList())
        // The list as it is now, read after the grants: an upload added meanwhile keeps its grant.
        val needed = store.uploads.value.filter { it.state != TransferState.Done }.flatMap { listOfNotNull(it.uri, it.grantUri) }.toSet() +
            heldFolders + pendingFolderUploadGrants(context)
        held
            .filter { it.uri.toString() !in needed }
            .forEach { runCatching { resolver.releasePersistableUriPermission(it.uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
    }

    /** Keeps read access to a folder picked for "Upload folder"; false if the picker gave none. */
    fun holdFolder(treeUri: Uri): Boolean = runCatching {
        context.contentResolver.takePersistableUriPermission(treeUri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        heldFolders += treeUri.toString()
    }.isSuccess

    /** The picked folder won't be uploaded after all (confirmation dismissed). */
    fun releaseFolder(treeUri: Uri) {
        heldFolders -= treeUri.toString()
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { releaseUnusedGrants() }
    }

    /** "Upload folder": recreates [folders] (see FolderUploadPlan) inside [destinationId], then uploads their files. */
    fun uploadFolder(accountId: String, destinationId: String, treeUri: Uri, folders: List<PlannedFolder>) {
        if (folders.isEmpty()) return
        askForNotificationsIfNeeded()
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val name = "${UUID.randomUUID()}.json"
            val job = FolderUploadJob(accountId, destinationId, treeUri.toString(), folders)
            File(folderUploadJobDir(context).apply { mkdirs() }, name).writeText(folderJobJson.encodeToString(FolderUploadJob.serializer(), job))
            // The saved job keeps the grant from here on.
            heldFolders -= treeUri.toString()
            val req = OneTimeWorkRequestBuilder<FolderUploadWorker>()
                .setInputData(workDataOf(FolderUploadWorker.KEY_JOB to name, FolderUploadWorker.KEY_TITLE to folders.first().name))
                .setConstraints(constraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, dev.finalish.core.network.SERVER_ERROR_BACKOFF_S, TimeUnit.SECONDS)
                .addTag(TAG_UPLOAD)
                .build()
            wm.enqueueUniqueWork("fup:$name", ExistingWorkPolicy.KEEP, req)
        }
    }

    fun download(accountId: String, asset: Asset) {
        askForNotificationsIfNeeded()
        val media = asset.media
        val existing = store.download(media.id)
        if (existing != null && existing.state in setOf(TransferState.Done, TransferState.Running, TransferState.Queued)) return
        store.upsertDownload(
            DownloadItem(
                fileId = media.id,
                accountId = accountId,
                projectId = media.projectId,
                name = media.name,
                kind = asset.kind,
                totalBytes = media.fileSize,
                // A run still stopping (cancel, then download again) no longer owns it from here on.
                workId = PENDING_WORK,
            ),
        )
        enqueueDownload(media.id, accountId)
    }

    /** Retries a failed or cancelled offline download. */
    fun retryDownload(fileId: String) {
        val d = store.download(fileId) ?: return
        if (d.state != TransferState.Failed && d.state != TransferState.Cancelled) return
        askForNotificationsIfNeeded()
        store.updateDownload(fileId) { it.copy(state = TransferState.Queued, error = null, workId = PENDING_WORK) }
        enqueueDownload(fileId, d.accountId)
    }

    private fun enqueueDownload(fileId: String, accountId: String) {
        scope.launch {
            val req = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setInputData(workDataOf(DownloadWorker.KEY_FILE to fileId, DownloadWorker.KEY_ACCOUNT to accountId))
                .setConstraints(constraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, dev.finalish.core.network.SERVER_ERROR_BACKOFF_S, TimeUnit.SECONDS)
                .addTag(TAG_DOWNLOAD)
                .build()
            // Cancelled while the settings loaded: nothing to start.
            if (store.download(fileId) == null) return@launch
            store.updateDownload(fileId) { it.copy(workId = req.id.toString()) }
            wm.enqueueUniqueWork("dl:$fileId", ExistingWorkPolicy.REPLACE, req)
        }
    }

    /**
     * "Download" on a folder: [items] into Download/Finalish/, through [FolderDownloadWorker].
     * [retryOf]: the entry in Transfers whose failed files these are ("Retry").
     */
    fun downloadFolder(accountId: String, folderName: String, items: List<PlannedDownload>, retryOf: String? = null) {
        if (items.isEmpty()) return
        askForNotificationsIfNeeded()
        val session = session()
        val name = "${UUID.randomUUID()}.json"
        val entryId = retryOf ?: name
        if (retryOf != null) {
            store.updateDeviceDownload(retryOf) { it.copy(state = TransferState.Queued, failedItems = emptyList(), failed = 0, error = null, jobFile = name) }
        } else {
            store.upsertDeviceDownload(
                DeviceDownload(
                    id = entryId, accountId = accountId, name = folderName, folder = true,
                    path = "Finalish/" + dev.finalish.core.util.Format.safeFileName(folderName, "folder"),
                    files = items.size, totalBytes = items.sumOf { it.size }, jobFile = name,
                ),
            )
        }
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val allowMetered = settings.current().cellularTransfers
            val workConstraints = constraints()
            fun stillActive() = isSession(session) &&
                store.deviceDownload(entryId)?.state in setOf(TransferState.Queued, TransferState.Running)
            if (!stillActive()) return@launch
            val jobFile = File(folderJobDir(context), name)
            val job = FolderDownloadJob(accountId, folderName, items, allowMetered = allowMetered, entryId = entryId)
            writeFolderJobAtomically(jobFile, job)
            if (!stillActive()) {
                jobFile.delete()
                return@launch
            }
            val req = OneTimeWorkRequestBuilder<FolderDownloadWorker>()
                .setInputData(workDataOf(FolderDownloadWorker.KEY_JOB to name, FolderDownloadWorker.KEY_TITLE to folderName))
                .setConstraints(workConstraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, dev.finalish.core.network.SERVER_ERROR_BACKOFF_S, TimeUnit.SECONDS)
                .addTag(TAG_DOWNLOAD)
                .build()
            // Named after the entry, so Transfers can cancel it.
            wm.enqueueUniqueWork("fdl:$entryId", ExistingWorkPolicy.KEEP, req)
        }
    }

    /** Stops a download to the Download folder: a folder's worker, or the system's download of one file. */
    fun cancelDeviceDownload(id: String) {
        // Said before the run is stopped: that's how it knows it wasn't the system (see FolderDownloadWorker).
        // Checked in the same step: a late tap on the notification must not undo a finished one.
        var found: DeviceDownload? = null
        store.updateDeviceDownload(id) {
            found = it.takeIf { it.state == TransferState.Queued || it.state == TransferState.Running }
            if (found == null) it
            else it.copy(state = TransferState.Cancelled, doneBytes = if (it.folder) it.savedBytes else it.doneBytes, systemIds = emptyList())
        }
        val d = found ?: return
        if (d.folder) {
            val job = File(folderJobDir(context), d.jobFile ?: id)
            job.delete()
            val cancel = wm.cancelUniqueWork("fdl:$id")
            cancelSystemDownloads(context, d.systemIds)
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { cancel.result.get() }
                // Again, if the run was saving it at that moment (a "Retry" since has its own).
                job.delete()
            }
        } else {
            runCatching { context.getSystemService(android.app.DownloadManager::class.java).remove(*d.systemIds.toLongArray()) }
        }
    }

    /**
     * Stops "Upload folder" while it still makes folders and queues files ([job]: its saved job's
     * file name). What is already in Transfers goes on.
     */
    fun cancelFolderUpload(job: String) {
        val file = File(folderUploadJobDir(context), job)
        // Deleted before the run is stopped: without it, the run knows it wasn't the system.
        file.delete()
        val cancel = wm.cancelUniqueWork("fup:$job")
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { cancel.result.get() }
            // Again, if the run was saving it at that moment.
            file.delete()
            releaseUnusedGrants()
        }
    }

    fun cancelDownload(fileId: String) {
        wm.cancelUniqueWork("dl:$fileId")
        store.removeDownload(fileId)
        // Partial files kept for a resume (a run still stopping deletes its own, see DownloadWorker).
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            store.offlineDir.listFiles { f -> f.name.startsWith("$fileId.") && f.name.endsWith(".part") }?.forEach { it.delete() }
        }
    }

    /**
     * Uploads [uris] into [folderId]. With [stackOnto] (a single file only), the upload
     * becomes the newest version of that file or version stack once it's on Frame.io.
     * [grantUri]: the picked folder whose read grant already covers [uris] ("Upload folder").
     */
    fun upload(accountId: String, folderId: String, folderName: String, uris: List<Uri>, stackOnto: Asset? = null, grantUri: Uri? = null) {
        if (uris.isEmpty()) return
        askForNotificationsIfNeeded()
        val prepared = uris.map { uri ->
            val (name, size) = describe(uri)
            val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull() ?: "application/octet-stream"
            val id = UUID.randomUUID().toString()
            UploadItem(
                id = id, accountId = accountId, folderId = folderId, folderName = folderName,
                uri = uri.toString(), name = name, mimeType = mime, totalBytes = size,
                stackOntoId = stackOnto?.takeIf { uris.size == 1 }?.id,
                stackOntoType = stackOnto?.takeIf { uris.size == 1 }?.type,
                grantUri = grantUri?.toString(),
            ) to uri
        }
        // Listed before any grant is taken, so releaseUnusedGrants never sees a grant without its upload.
        store.addUploads(prepared.map { it.first })
        prepared.forEach { (item, uri) ->
            val persisted = uri.scheme == "file" || grantUri != null || runCatching {
                context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }.isSuccess
            if (persisted) enqueueUpload(item.id, freshUpload) else stage(item.id, uri)
        }
    }

    /**
     * Files shared from another app come with a read grant that ends with our activity, while
     * the upload may wait for Wi-Fi or retry much later: upload from a private copy instead.
     */
    private fun stage(id: String, uri: Uri) {
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val copy = store.stagedFile(id)
            runCatching {
                (context.contentResolver.openInputStream(uri) ?: error("Cannot read file")).use { input ->
                    copy.outputStream().use { input.copyTo(it) }
                }
            }.onSuccess {
                // The copy also knows the size when the sharing app didn't say. Cancelled meanwhile:
                // nothing to send.
                val kept = store.updateUploadIf(id, mine = freshUpload) { it.copy(uri = Uri.fromFile(copy).toString(), totalBytes = copy.length()) }
                if (!kept) {
                    copy.delete()
                    return@launch
                }
                enqueueUpload(id, freshUpload)
            }.onFailure {
                copy.delete()
                store.updateUploadIf(id, mine = freshUpload) {
                    it.copy(state = TransferState.Failed, error = context.getString(R.string.core_transfer_read_failed))
                }
            }
        }
    }

    /** Sends it again; an upload that only missed "as new version" just retries the stacking. */
    fun retryUpload(id: String) {
        val u = store.upload(id) ?: return
        // Only a failed or cancelled one is sent again, never one done meanwhile (see markQueued).
        if (u.state == TransferState.Done && u.remoteFileId != null && u.stackOntoId != null) retryStack(u) else enqueueUpload(id, retryableUpload)
    }

    private val restacking = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun retryStack(u: UploadItem) {
        if (!restacking.add(u.id)) return
        scope.launch {
            try {
                val e = stackUpload(context, u, u.stackOntoId!!, u.remoteFileId!!)
                store.updateUpload(u.id) {
                    it.copy(error = e?.let { err -> context.getString(R.string.core_transfer_not_stacked, err.userMessage(context)) })
                }
            } finally {
                restacking -= u.id
            }
        }
    }

    /**
     * Shows an "Import from link" in Transfers and follows it: Frame.io already accepted
     * it as [remoteFileId] and is fetching [url] itself.
     */
    fun trackImport(accountId: String, folderId: String, folderName: String, remoteFileId: String, name: String, url: String) {
        val id = UUID.randomUUID().toString()
        store.addUpload(
            UploadItem(
                id = id, accountId = accountId, folderId = folderId, folderName = folderName,
                uri = url, name = name, mimeType = "", totalBytes = 0,
                state = TransferState.Running, remoteFileId = remoteFileId, remoteSource = url,
            ),
        )
        watchImport(id)
    }

    internal fun watchImport(id: String, delayMs: Long = 0) {
        val req = OneTimeWorkRequestBuilder<ImportWatchWorker>()
            .setInputData(workDataOf(UploadWorker.KEY_UPLOAD to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .addTag(TAG_UPLOAD)
            .build()
        wm.enqueueUniqueWork("import:$id", ExistingWorkPolicy.REPLACE, req)
    }

    fun cancelUpload(id: String) {
        // Only an upload still under way: a finished or already stopped one keeps its file, and one
        // whose parts all went through is left to finish. Decided and marked in one step, so a run
        // finishing at that moment can't be overwritten; the stopping run then writes nothing.
        val cancelled = store.markCancelled(id) ?: return
        wm.cancelUniqueWork("up:$id")
        wm.cancelUniqueWork("import:$id")
        // A local upload already created on Frame.io would stay there half-uploaded: remove it,
        // unless every part went through after all (see discardCancelledUpload). Saved, and only
        // while the upload is still listed: a sign-out clearing it at the same moment leaves nothing.
        val discard = cancelled.discard() ?: return
        if (store.addDiscard(discard)) scheduleDiscard(discard)
    }

    /**
     * Checks [discard] once the grace period after its cancel is over, through [DiscardWorker]: it
     * runs even if the app is killed or frozen meanwhile, once online. Always waits before asking,
     * however many parts the upload noted: parts in flight may still land and complete the file (and
     * one accepted just before the app was killed may not be noted), and Frame.io says so only once
     * it has put them together.
     */
    private fun scheduleDiscard(discard: PendingDiscard) {
        val wait = (discard.cancelledAt + CANCEL_GRACE_MS - System.currentTimeMillis()).coerceIn(0, CANCEL_GRACE_MS)
        val req = OneTimeWorkRequestBuilder<DiscardWorker>()
            .setInputData(workDataOf(DiscardWorker.KEY_TOKEN to discard.token))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(wait, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, dev.finalish.core.network.SERVER_ERROR_BACKOFF_S, TimeUnit.SECONDS)
            .addTag(TAG_DISCARD)
            .build()
        wm.enqueueUniqueWork("discard:${discard.token}", ExistingWorkPolicy.KEEP, req)
    }

    /**
     * [DiscardWorker]'s run [attempt] for the discard saved as [token] (see discardCancelledUpload).
     * True when settled (or given up on); false to ask again later. Stopped by [signOut], and never
     * deletes once the session it started in has ended.
     */
    internal suspend fun runDiscard(token: String, attempt: Int): Boolean {
        val session = sessionEpoch.get()
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        job?.let { sessionJobs += it }
        try {
            val discard = store.pendingDiscard(token) ?: return true
            val settled = discardCancelledUpload(
                dev.finalish.FinalishApp.container(context).api, store, discard,
                // Signed out meanwhile: the next session never deletes the previous one's files.
                mayDelete = { sessionEpoch.get() == session },
            ) { item, markDone ->
                completeUpload(
                    context, item, discard.remoteFileId, markDone,
                    update = { block -> store.updateUploadIf(item.id, mine = { it.workId == token }, block = block) },
                )
            }
            if (!settled && attempt + 1 < MAX_DISCARD_ATTEMPTS) return false
            // Settled, or Frame.io never said: the file is left as it is.
            if (sessionEpoch.get() == session) store.removeDiscard(token)
            return true
        } finally {
            job?.let { sessionJobs -= it }
        }
    }

    /**
     * Work of the session running now: what may delete a file on Frame.io (see runDiscard,
     * [inSession]) or queue uploads (a folder upload, see [sessionWork]). [signOut] stops it and
     * waits for it.
     */
    private val sessionJobs = java.util.concurrent.ConcurrentHashMap.newKeySet<kotlinx.coroutines.Job>()

    /**
     * Runs [block] (a DELETE of a file this session made) to its end even if the caller is cancelled
     * (a worker stopped by the cancel that left the file), unless the session [session] has ended:
     * then nothing runs, and a [signOut] landing meanwhile stops it and waits for it. Returns once it
     * is over.
     */
    internal suspend fun inSession(session: Int, block: suspend () -> Unit) {
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val me = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!
            // Listed before the session is checked: a sign-out from here on stops it.
            sessionJobs += me
            try {
                if (isSession(session)) block()
            } finally {
                sessionJobs -= me
            }
        }
        job.start()
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { job.join() }
    }

    /**
     * Runs [block] (a check that may delete a file this session made, see completedStaleFile, or a
     * folder upload queuing its files, see FolderUploadWorker) as work of the session: a [signOut] landing meanwhile stops it and waits for it. Unlike
     * [inSession] it stops with its caller (a worker stopped by WorkManager). Listed before [block]
     * runs, so [block] only has to check the session right before its DELETE.
     */
    internal suspend fun <T> sessionWork(block: suspend () -> T): T = kotlinx.coroutines.coroutineScope {
        val me = coroutineContext[kotlinx.coroutines.Job]!!
        sessionJobs += me
        try {
            block()
        } finally {
            sessionJobs -= me
        }
    }

    /** Bumped by [signOut]: work started in an earlier session must not act on the account signed in since. */
    private val sessionEpoch = java.util.concurrent.atomic.AtomicInteger()

    /** The session now, for [isSession]: work captures it when it starts. */
    internal fun session(): Int = sessionEpoch.get()

    /** No sign-out happened since [session] was taken. */
    internal fun isSession(session: Int): Boolean = sessionEpoch.get() == session

    /** Drops expired presigned part URLs from stored uploads so signed S3 links don't linger on disk. */
    internal fun pruneExpiredPartUrls(now: Long = System.currentTimeMillis()) {
        store.uploads.value.forEach { item ->
            val created = item.partsCreatedAt
            if (item.partUrls != null && created != null && now - created >= UploadWorker.RESUME_WINDOW_MS) {
                store.updateUploadIf(
                    item.id,
                    mine = { it.partUrls != null && it.partsCreatedAt == created },
                ) { it.copy(partUrls = null) }
            }
        }
    }

    /**
     * After process death, re-starts uploads that show as queued but have no work behind them:
     * ones killed while their shared file was being copied, before any work was enqueued.
     */
    fun reconcileUploads() {
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            store.awaitLoaded()
            pruneExpiredPartUrls()
            store.uploads.value
                .filter { it.state == TransferState.Queued && it.remoteSource == null }
                .forEach { item ->
                    val infos = runCatching { wm.getWorkInfosForUniqueWork("up:${item.id}").get() }.getOrDefault(emptyList())
                    if (infos.any { !it.state.isFinished }) return@forEach
                    val readable = item.uri.startsWith("file:") ||
                        context.contentResolver.persistedUriPermissions.any { it.uri.toString() == item.uri && it.isReadPermission }
                    // Only if it is still as it was looked at (not cancelled or queued again meanwhile).
                    val unchanged: (UploadItem) -> Boolean = { it.state == TransferState.Queued && it.workId == item.workId }
                    if (readable) {
                        enqueueUpload(item.id, unchanged)
                    } else {
                        // The copy was cut short and the sharing app's grant is gone.
                        val failed = store.updateUploadIf(item.id, mine = unchanged) {
                            it.copy(state = TransferState.Failed, error = context.getString(R.string.core_transfer_read_failed))
                        }
                        if (failed) store.dropStaged(item.id)
                    }
                }
            // Cancels whose check was never scheduled (killed right after the cancel); KEEP leaves
            // the ones WorkManager already has alone.
            store.pendingDiscards().forEach { scheduleDiscard(it) }
        }
    }

    /**
     * Signing out: stops every transfer and offline-comment sync and forgets them, so the next
     * account never sends the previous one's uploads or comments, nor sees its offline files.
     * The store is always cleared, even when a step before fails; that failure is thrown after it,
     * so the end of the session is not noted as done (AuthManager runs the cleanup again).
     */
    // Blocking (disk and DownloadManager): called off the main thread by the end-of-session cleanup.
    suspend fun signOut() {
        // A cancel's removal of its half-made file must not run once signed out, nor with the next
        // account: stop them, and wait (a call in flight is cancelled too) before the session ends,
        // as a new sign-in waits for this cleanup.
        sessionEpoch.incrementAndGet()
        var failure: Throwable? = null
        // Each step on its own: one that fails skips neither the others nor the clear.
        suspend fun step(block: suspend () -> Unit) {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                dev.finalish.core.util.AppLog.w("Sign-out: a transfer cleanup step failed", t)
                failure?.addSuppressed(t) ?: run { failure = t }
            }
        }
        try {
            step { store.awaitLoaded() }
            step { stopDiscards() }
            step { wm.cancelAllWorkByTag(TAG_DISCARD) }
            step { wm.cancelAllWorkByTag(TAG_UPLOAD) }
            step { wm.cancelAllWorkByTag(TAG_DOWNLOAD) }
            step { wm.cancelUniqueWork(COMMENT_SYNC) }
            // Downloads already handed to the system would go on without us: stop the unfinished ones
            // while their ids are still known. Finished files stay in Download (removing those deletes them).
            step { cancelSystemDownloads(context, store.deviceDownloads.value.flatMap { it.systemIds }) }
            step { folderJobDir(context).deleteRecursively() }
            // Saved "Upload folder" jobs too: a worker WorkManager failed to cancel must not find one
            // in the next session. Their folder grants are released below, once the uploads are cleared.
            step { folderUploadJobDir(context).deleteRecursively() }
            step { heldFolders.clear() }
        } finally {
            // Work of the session that started during the steps above (a folder upload WorkManager
            // started before its job was deleted, a check reading the session after the first bump)
            // is stopped and awaited before the transfers are cleared, so it can't add to them after.
            sessionEpoch.incrementAndGet()
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { stopDiscards() }
            // Forgets the saved discards with the uploads, in one step: a cancel landing from here on
            // finds nothing to cancel, and one that landed meanwhile can no longer save its discard.
            store.clearAll()
            // Nothing needs a granted file or folder any more. Released here, not left to the uploads
            // observer: it doesn't fire when no upload was pending (only a picked or saved folder held one).
            runCatching { releaseUnusedGrants() }
            // A check that started during this cleanup (its session read after the first bump) acts
            // on nothing any more: stop it too.
            sessionEpoch.incrementAndGet()
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { stopDiscards() }
        }
        failure?.let { throw it }
    }

    private suspend fun stopDiscards() {
        val pending = sessionJobs.toList()
        pending.forEach { it.cancel() }
        kotlinx.coroutines.withTimeoutOrNull(5_000) { pending.forEach { it.join() } }
    }

    /** Queues upload [id] for a new run, only when [from] holds for it (see markQueued). */
    private fun enqueueUpload(id: String, from: (UploadItem) -> Boolean) {
        // A run still stopping (cancel, then retry) no longer owns the upload from here on.
        val pending = store.markQueued(id, from) ?: return
        UploadBatch.join(id, store)
        scope.launch {
            val req = OneTimeWorkRequestBuilder<UploadWorker>()
                .setInputData(workDataOf(UploadWorker.KEY_UPLOAD to id))
                .setConstraints(constraints())
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, dev.finalish.core.network.SERVER_ERROR_BACKOFF_S, TimeUnit.SECONDS)
                .addTag(TAG_UPLOAD)
                .build()
            // Cancelled (or queued again) while the settings loaded: nothing to start. Checked and
            // handed over in one step, so a cancel landing in between is never overwritten.
            if (!store.claimQueued(id, pending, req.id.toString())) return@launch
            wm.enqueueUniqueWork("up:$id", ExistingWorkPolicy.REPLACE, req)
        }
    }

    fun queueOfflineComment(accountId: String, fileId: String, draft: CommentDraft): PendingComment {
        val p = PendingComment(UUID.randomUUID().toString(), accountId, fileId, draft)
        store.addPending(p)
        scheduleCommentSync()
        return p
    }

    fun scheduleCommentSync() {
        if (store.pendingComments.value.isEmpty()) return
        val req = OneTimeWorkRequestBuilder<CommentSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, dev.finalish.core.network.SERVER_ERROR_BACKOFF_S, TimeUnit.SECONDS)
            .build()
        // Append: a comment queued while a sync runs is sent by a run after it, not skipped.
        wm.enqueueUniqueWork(COMMENT_SYNC, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    /** Display name and size of a shared or picked file. */
    fun describe(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment ?: "upload"
        var size = -1L
        // A shared file whose read grant is gone answers with a SecurityException: no crash, the
        // upload then fails with "Couldn't read the shared file" (feedback #16's crash).
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        c.getString(0)?.let { name = it }
                        if (!c.isNull(1)) size = c.getLong(1)
                    }
                }
        }
        if (size < 0) {
            // UNKNOWN_LENGTH (-1) is no size to give Frame.io.
            size = runCatching { context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull()
                ?.takeIf { it >= 0 } ?: 0L
        }
        return name to size
    }

    private companion object {
        const val TAG_DOWNLOAD = "download"
        const val TAG_UPLOAD = "upload"
        const val TAG_DISCARD = "upload-discard"
        /** Times a cancelled upload's file is asked about before it is left as it is. */
        const val MAX_DISCARD_ATTEMPTS = 10
        const val COMMENT_SYNC = "comment-sync"
        /** [DownloadItem.workId] between queueing and enqueueing: no run owns it (uploads: markQueued). */
        const val PENDING_WORK = "pending"
        /** How long a cancel waits before asking Frame.io about a file its last parts may have completed. */
        const val CANCEL_GRACE_MS = 2 * 60_000L
    }
}
