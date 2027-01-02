package dev.finalish.core.transfer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import dev.finalish.core.notify.privateOnLockscreen
import androidx.core.app.NotificationCompat
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dev.finalish.FinalishApp
import dev.finalish.R
import dev.finalish.core.model.Asset
import dev.finalish.core.model.MediaKind
import dev.finalish.core.network.userMessage
import dev.finalish.core.util.AppLog
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

internal object TransferNotifications {
    const val CHANNEL = "transfers"
    private const val CANCEL_ALL_REQUEST = 0x0F1B
    private const val CANCEL_UPLOAD_REQUEST = 0x0F1C
    private const val CANCEL_TRANSFER_REQUEST = 0x0F1D

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.channel_transfers), NotificationManager.IMPORTANCE_LOW)
                    .apply { description = context.getString(R.string.channel_transfers_desc) },
            )
        }
    }

    /**
     * Ongoing transfer notification: name, destination, percentage, bytes, speed and
     * time left, with a Cancel action; tapping it opens the app. Cancel stops the run [workId]
     * (downloads), or cancels upload [uploadId] the way Transfers does
     * (TransferManager.cancelUpload), or every upload with [cancelAll]. A folder's download
     * [downloadId] or upload [folderUploadJob] is cancelled by name too, so its run can tell the
     * user's Cancel from a stop by the system.
     */
    fun foreground(
        context: Context,
        id: Int,
        title: String,
        progress: Float?,
        upload: Boolean = true,
        detail: String? = null,
        destination: String? = null,
        workId: java.util.UUID? = null,
        uploadId: String? = null,
        cancelAll: Boolean = false,
        downloadId: String? = null,
        folderUploadJob: String? = null,
    ): ForegroundInfo {
        ensureChannel(context)
        val percent = progress?.let { (it * 100).toInt().coerceIn(0, 100) }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            android.app.PendingIntent.getActivity(
                context, 0, it,
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        val text = detail ?: context.getString(if (upload) R.string.core_transfer_preparing_upload else R.string.core_transfer_preparing_download)
        val sub = listOfNotNull(
            percent?.let { "$it%" },
            destination?.let { context.getString(if (upload) R.string.core_transfer_to_destination else R.string.core_transfer_from_source, it) },
        ).joinToString(" · ").ifEmpty { null }
        val b = NotificationCompat.Builder(context, CHANNEL)
            .privateOnLockscreen(context, CHANNEL, R.string.core_notify_public_transfer)
            .setSmallIcon(if (upload) android.R.drawable.stat_sys_upload else android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(sub)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .setProgress(100, percent ?: 0, percent == null)
        if (uploadId != null) {
            // Not WorkManager's cancel: that would only stop the run, leaving the upload queued (it
            // resumes on the next start) and its half-made file on Frame.io.
            val i = android.content.Intent(context, dev.finalish.core.notify.NotificationActionReceiver::class.java)
                .setAction(dev.finalish.core.notify.NotificationActionReceiver.CANCEL_UPLOAD)
                .putExtra(dev.finalish.core.notify.NotificationActionReceiver.EXTRA_UPLOAD, uploadId)
                // One PendingIntent per upload: a tap on an action the shade hasn't redrawn yet still
                // cancels the upload it was shown for, never the one that replaced it.
                .setData(("finalish-internal://cancel-upload/" + android.net.Uri.encode(uploadId)).toUri())
            b.addAction(
                android.R.drawable.ic_menu_close_clear_cancel, context.getString(R.string.core_transfer_cancel),
                android.app.PendingIntent.getBroadcast(
                    context, CANCEL_UPLOAD_REQUEST, i,
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        } else if (downloadId != null || folderUploadJob != null) {
            val receiver = dev.finalish.core.notify.NotificationActionReceiver
            val (action, target) = if (downloadId != null) receiver.CANCEL_DOWNLOAD to downloadId else receiver.CANCEL_FOLDER_UPLOAD to folderUploadJob!!
            val i = android.content.Intent(context, dev.finalish.core.notify.NotificationActionReceiver::class.java)
                .setAction(action)
                .putExtra(receiver.EXTRA_TRANSFER, target)
                // One PendingIntent per transfer, as above.
                .setData(("finalish-internal://cancel-transfer/" + android.net.Uri.encode(target)).toUri())
            b.addAction(
                android.R.drawable.ic_menu_close_clear_cancel, context.getString(R.string.core_transfer_cancel),
                android.app.PendingIntent.getBroadcast(
                    context, CANCEL_TRANSFER_REQUEST, i,
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        } else if (workId != null) {
            b.addAction(
                android.R.drawable.ic_menu_close_clear_cancel, context.getString(R.string.core_transfer_cancel),
                androidx.work.WorkManager.getInstance(context).createCancelPendingIntent(workId),
            )
        } else if (cancelAll) {
            val i = android.content.Intent(context, dev.finalish.core.notify.NotificationActionReceiver::class.java)
                .setAction(dev.finalish.core.notify.NotificationActionReceiver.CANCEL_UPLOADS)
            b.addAction(
                android.R.drawable.ic_menu_close_clear_cancel, context.getString(R.string.core_transfer_cancel_all),
                android.app.PendingIntent.getBroadcast(
                    context, CANCEL_ALL_REQUEST, i,
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        }
        val n = b.build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(id, n)
        }
    }
}

/**
 * Uploads started together share one notification ("Uploading 3 files"), with the
 * batch's combined progress and speed. A batch ends when none of its files is active.
 */
internal object UploadBatch {
    const val NOTIFICATION_ID = 0x0F1A
    private val ids = LinkedHashSet<String>()
    private val meter = RateMeter()

    data class Summary(
        val count: Int,
        val active: Int,
        val done: Long,
        val total: Long,
        val title: String,
        val destination: String?,
        /** The batch's only upload, for its notification's Cancel. */
        val only: String? = null,
    )

    @Synchronized fun join(id: String, store: TransferStore) {
        val byId = store.uploads.value.associateBy { it.id }
        if (ids.none { byId[it]?.state.isActive() }) {
            ids.clear()
            meter.reset()
        }
        ids += id
    }

    @Synchronized fun summary(store: TransferStore, context: Context? = null): Summary? {
        val byId = store.uploads.value.associateBy { it.id }
        return summarize(ids.mapNotNull { byId[it] }, context)
    }

    /** The batch's title is in English without a [context] (tests), in the app's language with one. */
    internal fun summarize(items: List<UploadItem>, context: Context? = null): Summary? {
        val batch = items.filter { it.state != TransferState.Cancelled }
        if (batch.isEmpty()) return null
        val active = batch.count { it.state.isActive() }
        val folders = batch.map { it.folderName }.filter { it.isNotBlank() }.distinct()
        val title = when {
            batch.size == 1 -> batch[0].name
            context != null -> context.resources.getQuantityString(R.plurals.core_transfer_uploading_files, batch.size, batch.size)
            else -> "Uploading ${batch.size} files"
        }
        return Summary(
            count = batch.size,
            active = active,
            done = batch.sumOf { if (it.state == TransferState.Done) it.totalBytes else it.doneBytes },
            total = batch.sumOf { it.totalBytes },
            title = when {
                batch.size <= 1 || active >= batch.size -> title
                context != null -> context.resources.getQuantityString(R.plurals.core_transfer_batch_done, batch.size - active, title, batch.size - active)
                else -> "$title · ${batch.size - active} done"
            },
            destination = folders.singleOrNull(),
            only = batch.singleOrNull()?.id,
        )
    }

    @Synchronized fun notification(context: Context, store: TransferStore): ForegroundInfo {
        val s = summary(store, context)
            ?: return TransferNotifications.foreground(context, NOTIFICATION_ID, context.getString(R.string.core_transfer_uploading_to_frameio), null)
        val progress = if (s.total > 0 && s.done > 0) s.done / s.total.toFloat() else null
        if (progress != null) meter.sample(s.done)
        return TransferNotifications.foreground(
            context, NOTIFICATION_ID, s.title, progress,
            detail = if (progress != null) transferLabel(context, s.done, s.total, meter.bytesPerSecond) else null,
            destination = s.destination,
            uploadId = s.only,
            cancelAll = s.count > 1,
        )
    }

    private fun TransferState?.isActive() = this == TransferState.Queued || this == TransferState.Running
}

/** Downloads a rendition for offline review, plus its metadata and comments. */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val c = FinalishApp.container(context)

    /** Like UploadWorker.updateOwn: a stopped run must not overwrite a newer run's state. */
    private fun TransferStore.updateOwn(fileId: String, persist: Boolean = true, block: (DownloadItem) -> DownloadItem) =
        updateDownload(fileId, persist) { if (owns(it)) block(it) else it }

    private fun owns(item: DownloadItem) = item.workId == null || item.workId == id.toString()

    override suspend fun getForegroundInfo(): ForegroundInfo =
        TransferNotifications.foreground(applicationContext, id.hashCode(), applicationContext.getString(R.string.core_transfer_downloading_offline), null)

    override suspend fun doWork(): Result {
        val fileId = inputData.getString(KEY_FILE) ?: return Result.failure()
        val account = inputData.getString(KEY_ACCOUNT) ?: return Result.failure()
        val store = c.transfers
        store.awaitLoaded()
        val item = store.download(fileId) ?: return Result.failure()
        // Superseded by a newer run of the same download: leave it to that one.
        if (!owns(item)) return Result.success()
        dev.finalish.core.util.runCatchingCancellable {
            setForeground(TransferNotifications.foreground(applicationContext, id.hashCode(), item.name, null, upload = false, workId = id))
        }

        return try {
            store.updateOwn(fileId) { it.copy(state = TransferState.Running, error = null) }
            val asset = c.repository.fileNow(account, fileId)
            val offlineQuality = c.settings.current().offlineQuality
            val downloadTarget = offlineDownloadTarget(asset, offlineQuality) ?: error(applicationContext.getString(R.string.viewer_msg_downloads_disabled))
            val url = downloadTarget.url
            val target = File(store.offlineDir, "$fileId.${downloadTarget.extension}")
            // A partial file from an earlier run (stopped by the system, or a lost process) is picked
            // up and continued; one still being written by a stopping run is left alone.
            adoptPartial(target)
            val meter = RateMeter()
            var lastNotify = 0L
            // The size of the rendition, saved once known: a resume after process death checks against it.
            var savedTotal = store.download(fileId)?.totalBytes ?: -1L
            download(url, target, expectedTotal = savedTotal) { done, total ->
                store.updateOwn(fileId, persist = total != savedTotal) { it.copy(doneBytes = done, totalBytes = total) }
                savedTotal = total
                val now = System.currentTimeMillis()
                if (now - lastNotify > 700) {
                    lastNotify = now
                    meter.sample(done)
                    setForegroundAsync(
                        TransferNotifications.foreground(
                            applicationContext, id.hashCode(), item.name, if (total > 0) done / total.toFloat() else null,
                            upload = false, detail = transferLabel(applicationContext, done, total, meter.bytesPerSecond), workId = id,
                        ),
                    )
                }
            }
            val thumb = asset.thumbnailUrl?.let { t ->
                dev.finalish.core.util.runCatchingCancellable {
                    File(store.offlineDir, "$fileId.thumb.jpg").also { download(t, it) { _, _ -> } }.absolutePath
                }.getOrNull()
            }
            // Cache file JSON and comments so the viewer works fully offline.
            dev.finalish.core.util.runCatchingCancellable { c.repository.file(account, fileId).collect {} }
            dev.finalish.core.util.runCatchingCancellable { c.repository.comments(account, fileId).collect {} }
            store.updateOwn(fileId) {
                it.copy(state = TransferState.Done, localPath = target.absolutePath, thumbnailPath = thumb, doneBytes = target.length(), totalBytes = target.length())
            }
            Result.success()
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) {
                // The system stopping the work (network lost, quota) is not the user cancelling it:
                // WorkManager runs it again, so show it as waiting. A cancel from the app has
                // already removed the item (TransferManager.cancelDownload), so this is a no-op then.
                store.updateOwn(fileId) { it.copy(state = TransferState.Queued) }
                // Cancelled from the app: nothing will resume it.
                if (store.download(fileId) == null) discardPartials(fileId)
                throw t
            }
            if (runAttemptCount < 3 && t.isTransient()) {
                store.updateOwn(fileId) { it.copy(state = TransferState.Queued, error = null) }
                Result.retry()
            } else {
                store.updateOwn(fileId) { it.copy(state = TransferState.Failed, error = t.userMessage(applicationContext)) }
                discardPartials(fileId)
                Result.failure()
            }
        }
    }

    /** This run's partial file for [target]: one per run, so a stopping run can't write into a newer run's. */
    private fun partOf(target: File) = File(target.parentFile, "${target.name}.$id.part")

    /**
     * Takes over the largest partial file earlier runs left for [target], with its saved identity;
     * the others are deleted.
     */
    private fun adoptPartial(target: File) {
        val now = System.currentTimeMillis()
        val parts = target.parentFile?.listFiles { f -> f.name.startsWith("${target.name}.") && f.name.endsWith(".part") }.orEmpty()
            // Written in the last seconds: a run that is still stopping. Not ours to touch.
            .filter { now - it.lastModified() > 10_000 }
            .sortedByDescending { it.length() }
        val mine = partOf(target)
        parts.firstOrNull()?.takeIf { it != mine }?.let { part ->
            partIdentity(mine).delete()
            if (part.renameTo(mine)) partIdentity(part).renameTo(partIdentity(mine))
        }
        parts.drop(1).forEach {
            it.delete()
            partIdentity(it).delete()
        }
    }

    private fun discardPartials(fileId: String) {
        c.transfers.offlineDir.listFiles { f -> f.name.startsWith("$fileId.") && (f.name.endsWith(".part") || f.name.endsWith(".part.id")) }
            ?.forEach { it.delete() }
    }

    /**
     * Downloads [url] into [target], continuing this run's partial file with a Range request when
     * it is still the same rendition (see [fetchResumable]). The partial file stays when the run
     * stops, so the next run can continue it.
     */
    private suspend fun download(url: String, target: File, expectedTotal: Long = -1, onProgress: (Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        val tmp = partOf(target)
        val start = fetchResumable(c.baseHttp, url, tmp, expectedTotal, onProgress)
        if (start > 0) dev.finalish.core.util.AppLog.i("Download resumed at $start bytes")
        if (!tmp.renameTo(target)) throw IOException("Could not save file")
        partIdentity(tmp).delete()
    }

    companion object {
        const val KEY_FILE = "file"
        const val KEY_ACCOUNT = "account"
    }
}

/** Multi-part upload to the presigned S3 URLs returned by `local_upload`. */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val c = FinalishApp.container(context)

    /**
     * Writes to the upload only while this run is the one it belongs to: a stopped run (cancelled,
     * then retried) can still finish a part or land in its catch after the retry has started, and
     * must not overwrite the new run's state or progress. See TransferManager.enqueueUpload.
     */
    private fun TransferStore.updateOwn(uploadId: String, persist: Boolean = true, block: (UploadItem) -> UploadItem) =
        updateUploadIf(uploadId, persist, mine = { owns(it) }, block = block)

    /** This attempt of this request (see uploadRunId): computed once, as every store read checks it. */
    private val runId = uploadRunId(id.toString(), params.runAttemptCount)

    // A cancel leaves a workId no run has (see markCancelled): from then on this run writes nothing.
    private fun owns(item: UploadItem) = item.ownedBy(runId)

    /** Upload [uploadId] as it is now, while this run may still work on it (see [workableBy]); else null. */
    private fun stillMine(uploadId: String) = c.transfers.upload(uploadId)?.takeIf { it.workableBy(runId) }

    /** This run may go on sending upload [uploadId]: not stopped, and still its own. */
    private fun keepGoing(uploadId: String) = !isStopped && stillMine(uploadId) != null

    override suspend fun getForegroundInfo(): ForegroundInfo {
        inputData.getString(KEY_UPLOAD)?.let { UploadBatch.join(it, c.transfers) }
        return UploadBatch.notification(applicationContext, c.transfers)
    }

    override suspend fun doWork(): Result {
        val uploadId = inputData.getString(KEY_UPLOAD) ?: return Result.failure()
        val store = c.transfers
        store.awaitLoaded()
        store.upload(uploadId) ?: return Result.failure()
        // The session this run started in: a sign-out since means its files are no longer ours to delete.
        val session = c.transferManager.session()
        // Superseded by a newer run of the same upload, cancelled, or already done (a run stopped
        // after noting it done, then retried by WorkManager): nothing to send. Otherwise this attempt
        // takes it over, and an earlier attempt still finishing a part writes nothing from here on.
        val item = store.adoptRun(uploadId, id.toString(), runAttemptCount) { isStopped } ?: return Result.success()
        // After a restart the in-memory batch is empty: rejoin it, so the notification keeps progress and Cancel.
        UploadBatch.join(uploadId, store)
        dev.finalish.core.util.runCatchingCancellable { setForeground(UploadBatch.notification(applicationContext, store)) }

        var source: PartSource? = null
        return try {
            // Resume an interrupted upload while its presigned URLs are still fresh;
            // otherwise create the file on Frame.io (again) and start over.
            // Read again: it may have been cancelled while the notification was set up.
            var current = stillMine(uploadId) ?: return Result.success()
            val now = System.currentTimeMillis()
            if (!current.canResume(now)) {
                // Killed after the last part went through but before noting it: the file is
                // complete on Frame.io (maybe already commented on), so finish instead of starting over.
                // When Frame.io can't be asked this throws, and the upload retries without deleting.
                // Deleted only while still this run's, in the session it started in; a sign-out
                // meanwhile stops it and waits for it (a worker stop still stops it too).
                val mayDelete = { stillMine(uploadId) != null && c.transferManager.isSession(session) }
                val checked = current
                c.transferManager.sessionWork { c.api.completedStaleFile(checked, now, mayDelete) }?.let { stale ->
                    AppLog.i("Upload found complete on Frame.io: not sent again")
                    return finish(item, stale)
                }
                // Cancelled or signed out while Frame.io was asked: create nothing.
                if (stillMine(uploadId) == null || !c.transferManager.isSession(session)) return Result.success()
                val created = c.api.createLocalUpload(
                    item.accountId, item.folderId,
                    kotlinx.serialization.json.buildJsonObject {
                        put("data", kotlinx.serialization.json.buildJsonObject {
                            put("name", kotlinx.serialization.json.JsonPrimitive(item.name))
                            put("file_size", kotlinx.serialization.json.JsonPrimitive(item.totalBytes))
                        })
                    },
                ).data
                val noted = store.updateOwn(uploadId) {
                    it.copy(
                        remoteFileId = created.id, partUrls = created.uploadUrls, partsCreatedAt = System.currentTimeMillis(),
                        remoteMediaType = created.mediaType, doneParts = emptyList(),
                    )
                }
                if (!noted) {
                    // Cancelled (or retried) while the file was being created: nothing else knows of
                    // it. No part was sent, so it can't be complete (unless it has none): remove it,
                    // unless signed out meanwhile (the next session never deletes this one's files).
                    if (created.uploadUrls.isNotEmpty()) {
                        c.transferManager.inSession(session) {
                            dev.finalish.core.util.runCatchingCancellable { c.api.delete(item.accountId, "files", created.id) }
                        }
                    }
                    return Result.success()
                }
                // Cancelled right after (the cancel then forgot the file, and removes it).
                current = stillMine(uploadId) ?: return Result.success()
            }
            val remoteId = current.remoteFileId ?: return Result.success()
            val urls = current.partUrls ?: return Result.success()
            val already = current.doneParts.toSet()
            val resumedBytes = urls.withIndex().filter { it.index in already }.sumOf { it.value.size }
            val running = store.updateUploadIf(uploadId, mine = { it.sending(runId, remoteId) }) {
                it.copy(state = TransferState.Running, error = null, doneBytes = resumedBytes)
            }
            // Cancelled meanwhile: send nothing (the cancel deals with the file).
            if (!running) return Result.success()
            val contentType = current.remoteMediaType ?: item.mimeType
            val uri = item.uri.toUri()
            val sent = AtomicLong(resumedBytes)
            val lastReport = AtomicLong(0L)
            val lastNotify = AtomicLong(0L)

            var offset = 0L
            val parts = urls.mapIndexed { i, part -> Triple(i, offset, part).also { offset += part.size } }
                .filter { it.first !in already }
            val partSource = PartSource(applicationContext.contentResolver, uri).also { source = it }
            val goOn = { keepGoing(uploadId) }
            suspend fun send(index: Int, start: Long, part: dev.finalish.core.model.UploadUrl) {
                putPart(partSource, start, part.size, part.url, contentType, goOn) { delta ->
                    val total = sent.addAndGet(delta)
                    val now = System.currentTimeMillis()
                    val prevReport = lastReport.get()
                    if (now - prevReport > 300 && lastReport.compareAndSet(prevReport, now)) {
                        store.updateUploadIf(uploadId, persist = false, mine = { it.sending(runId, remoteId) }) { it.copy(doneBytes = total) }
                        val prevNotify = lastNotify.get()
                        if (now - prevNotify > 700 && lastNotify.compareAndSet(prevNotify, now)) {
                            setForegroundAsync(UploadBatch.notification(applicationContext, store))
                        }
                    }
                }
                // Part accepted: remember it so a later attempt skips it. Not ours any more (cancelled
                // meanwhile, or a later attempt sends another file): stop everything, no further part may start.
                if (!store.notePart(uploadId, runId, remoteId, index, sent.get())) throw UploadStopped()
            }
            // A real file: each part opens its own descriptor at its offset, a few at a time. A pipe
            // (e.g. a cloud provider streaming the file): one stream, read once, part after part.
            sendParts(parts, parallel = partSource.seekable, keepGoing = goOn) { (index, start, part) -> send(index, start, part) }
            finish(item, remoteId)
        } catch (t: Throwable) {
            // Cancelled, retried by a newer run, cleared, or done (stopped while finishing it, after
            // it was noted done): this run writes nothing, and must not run again.
            if (stillMine(uploadId) == null) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                return Result.success()
            }
            // A stop surfaces as CancellationException, or as UploadStopped when it lands while a part
            // is being sent.
            if (t is kotlinx.coroutines.CancellationException || t is UploadStopped || isStopped) {
                // Only the store knows whether the user cancelled (TransferManager.cancelUpload marks it
                // first, and noteStopped leaves it); before Android 12 the stop reason can't tell a system
                // stop from a cancel.
                store.noteStopped(uploadId, runId, TransferState.Queued)
                if (t is kotlinx.coroutines.CancellationException) throw t
                return Result.retry()
            }
            if (t is PartRejected) {
                // Expired/invalid presigned URL: drop it so the next attempt starts fresh.
                store.updateUploadIf(uploadId, mine = { it.workableBy(runId) }) { it.copy(partsCreatedAt = 0) }
            }
            // Network drops are common on mobile: keep retrying (with backoff) and resume each time.
            if (worthRetrying(runAttemptCount, t)) {
                store.noteStopped(uploadId, runId, TransferState.Queued)
                Result.retry()
            } else {
                store.noteStopped(uploadId, runId, TransferState.Failed, t.userMessage(applicationContext))
                Result.failure()
            }
        } finally {
            source?.close()
        }
    }

    /**
     * Every part is on Frame.io as [remoteId]: shows the upload as done and does what follows an
     * upload, unless this run no longer owns it (cancelled, or retried by a newer run): then the
     * upload, its staged copy and what follows are left to whoever has it now.
     */
    private suspend fun finish(item: UploadItem, remoteId: String): Result {
        val store = c.transfers
        completeUpload(
            applicationContext, item, remoteId,
            markDone = { store.markDone(item.id, remoteId) { owns(it) && it.state != TransferState.Cancelled } },
            update = { block -> store.updateOwn(item.id, block = block) },
        )
        return Result.success()
    }

    /** Storage refused a part: its presigned URL expired (403), or the multipart upload is gone (404). */
    internal class PartRejected(code: Int) : IOException("Upload part rejected ($code)")

    private suspend fun putPart(
        source: PartSource,
        start: Long,
        size: Long,
        url: String,
        contentType: String,
        keepGoingNow: () -> Boolean,
        onBytes: (Long) -> Unit,
    ) {
        // Also stops when this part's coroutine is cancelled (a sibling part failed, or the run stopped).
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        val keepGoing = { job?.isActive != false && keepGoingNow() }
        // OkHttp may send the body again (connection retry): count each byte once.
        var counted = 0L
        val body = object : RequestBody() {
            override fun contentType() = contentType.toMediaTypeOrNull()
            override fun contentLength() = size
            override fun writeTo(sink: BufferedSink) {
                if (counted > 0) {
                    onBytes(-counted)
                    counted = 0
                }
                // Cancelled before (or between) attempts: don't start sending this part.
                if (!keepGoing()) throw UploadStopped()
                source.read(start) { stream ->
                    val buf = ByteArray(128 * 1024)
                    var remaining = size
                    while (remaining > 0) {
                        // A cancelled upload stops sending instead of finishing parts in flight: checked on
                        // the store too, as WorkManager stops the run only a moment after the cancel.
                        if (!keepGoing()) throw UploadStopped()
                        val n = stream.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (n < 0) throw java.io.FileNotFoundException("Upload source ended early ($remaining bytes remaining)")
                        sink.write(buf, 0, n)
                        remaining -= n
                        counted += n
                        onBytes(n.toLong())
                    }
                }
            }
        }
        val req = Request.Builder().url(url).put(body).header("x-amz-acl", "private").build()
        // Cancelled with the coroutine: the part stops at once instead of being sent to the end.
        c.baseHttp.newCall(req).executeCancellable().use { resp ->
            // 403: the URL expired. 404: the multipart upload is gone (completed or aborted) on storage's side.
            if (resp.code == 403 || resp.code == 404) throw PartRejected(resp.code)
            if (!resp.isSuccessful) throw IOException("Upload part failed (${resp.code})")
        }
    }

    companion object {
        const val KEY_UPLOAD = "upload"
        /** Presigned part URLs are short-lived; only resume within this window. */
        const val RESUME_WINDOW_MS = 6L * 60 * 60 * 1000
        /** Times an upload is tried again after a transient failure before it shows as failed. */
        const val MAX_RETRIES = 8

        /** Run [runAttemptCount] (0 for the first) failed with [t]: true to try again later, false to give up. */
        internal fun worthRetrying(runAttemptCount: Int, t: Throwable): Boolean = runAttemptCount < MAX_RETRIES && t.isTransient()
    }
}

/**
 * After a cancel's grace period, checks the half-made file the cancelled upload left on Frame.io and
 * removes it once Frame.io says it is incomplete (see TransferManager.cancelUpload and runDiscard).
 */
class DiscardWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val token = inputData.getString(KEY_TOKEN) ?: return Result.failure()
        val container = FinalishApp.container(applicationContext)
        container.transfers.awaitLoaded()
        val settled = container.transferManager.runDiscard(token, runAttemptCount)
        return if (settled) Result.success() else Result.retry()
    }

    companion object {
        const val KEY_TOKEN = "token"
    }
}

/**
 * Every part of [item] is on Frame.io as [remoteId]. [markDone] shows the upload as done, and is
 * false when it is no longer the caller's (cancelled, or retried meanwhile): then nothing else is
 * done, as its staged copy and file may belong to a newer run. Otherwise does what follows an
 * upload: keeps a thumbnail and drops the private copy, watches the file for comments and stacks
 * it ("As new version of…"). [update] writes to the upload only while it is still the caller's.
 * Shared by [UploadWorker] and a cancel that turned out too late (see discardCancelledUpload).
 */
internal suspend fun completeUpload(
    context: Context,
    item: UploadItem,
    remoteId: String,
    markDone: () -> Boolean,
    update: ((UploadItem) -> UploadItem) -> Unit,
): Boolean {
    val c = FinalishApp.container(context)
    val store = c.transfers
    // Before it shows as done, so a folder refreshing on that gets the new file.
    c.repository.invalidateFolder(item.accountId, item.folderId)
    if (!markDone()) return false
    if (store.stagedFile(item.id).exists()) {
        saveThumbnail(store.stagedFile(item.id), item.mimeType, store.stagedThumb(item.id))
            ?.let { t -> update { it.copy(thumbnailPath = t.absolutePath) } }
        store.dropStaged(item.id, keepThumb = true)
    }
    // Its project, so comments count on the right card (the check fills it in otherwise).
    val projectId = dev.finalish.core.util.runCatchingCancellable { c.repository.folder(item.accountId, item.folderId).projectId }.getOrDefault("")
    c.activityWatch.watchUpload(item.accountId, projectId, remoteId, item.name)
    dev.finalish.core.notify.ActivityWatch.checkAfterUpload(context)
    // "As new version of…"; the upload stays in the folder (and says so) if that fails.
    item.stackOntoId?.let { target ->
        stackUpload(context, item, target, remoteId)?.let { e ->
            update { it.copy(error = context.getString(R.string.core_transfer_not_stacked, e.userMessage(context))) }
        }
    }
    return true
}

/**
 * Reads the parts of the file being uploaded. A real file (it has a size) is seekable: each part
 * opens its own descriptor and jumps to its offset, so parts can go in parallel. A pipe (a provider
 * streaming the content, no size) can't seek: one stream stays open and is read once from start to
 * end, part after part, instead of reopening it and skipping everything before each part (quadratic
 * on a long file). Reopening and skipping is left for a resume or a part OkHttp sends again.
 */
internal class PartSource(private val resolver: android.content.ContentResolver, private val uri: android.net.Uri) : java.io.Closeable {
    val seekable: Boolean = runCatching {
        resolver.openFileDescriptor(uri, "r")?.use { it.statSize >= 0 } ?: false
    }.getOrDefault(false)

    private var stream: java.io.InputStream? = null
    private var position = 0L

    /** Calls [block] with a stream positioned at [start]; the stream is only valid inside it. */
    fun read(start: Long, block: (java.io.InputStream) -> Unit) {
        if (seekable) {
            val pfd = resolver.openFileDescriptor(uri, "r") ?: throw IOException("Cannot read file")
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                input.channel.position(start)
                block(input)
            }
            return
        }
        synchronized(this) {
            val input = stream?.takeIf { position == start } ?: reopenAt(start)
            val counting = object : java.io.FilterInputStream(input) {
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (it > 0) position += it }

                override fun close() = Unit // shared: stays open for the next part
            }
            try {
                block(counting)
            } catch (t: Throwable) {
                // Position unknown after a failure: start from a fresh stream next time.
                dropStream()
                throw t
            }
        }
    }

    private fun reopenAt(start: Long): java.io.InputStream {
        dropStream()
        val input = resolver.openInputStream(uri) ?: throw IOException("Cannot read file")
        var skipped = 0L
        while (skipped < start) {
            val s = input.skip(start - skipped)
            if (s <= 0) {
                input.close()
                throw IOException("Seek failed")
            }
            skipped += s
        }
        stream = input
        position = start
        return input
    }

    private fun dropStream() {
        runCatching { stream?.close() }
        stream = null
        position = 0
    }

    override fun close() = synchronized(this) { dropStream() }
}

/** Sends comments that were written while offline. */
class CommentSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val c = FinalishApp.container(context)

    override suspend fun doWork(): Result {
        c.transfers.awaitLoaded()
        val session = c.transferManager.session()
        return c.transferManager.sessionWork { run(session) }
    }

    private suspend fun run(session: Int): Result {
        var failed = false
        for (p in c.transfers.pendingComments.value) {
            if (!c.transferManager.isSession(session)) return Result.success()
            // Deleted from the viewer since this run started: don't send it.
            if (c.transfers.pendingComments.value.none { it.localId == p.localId }) continue
            dev.finalish.core.util.runCatchingCancellable {
                // Idempotence: a send whose answer was lost (connection dropped, process killed) may
                // still have created the comment. Each send is recorded first (attemptedAt, saved to
                // disk); when a pending comment was already sent once, look for it on the file (same
                // text, created since that attempt) before sending it again.
                if (p.attemptedAt != null && alreadyPosted(p, p.attemptedAt)) return@runCatchingCancellable null
                if (!c.transferManager.isSession(session)) return@runCatchingCancellable null
                withContext(Dispatchers.IO) { c.transfers.markPendingAttempted(p.localId, System.currentTimeMillis()) }
                if (!c.transferManager.isSession(session)) return@runCatchingCancellable null
                c.repository.createComment(p.accountId, p.fileId, p.draft)
            }
                .onSuccess { created ->
                    if (!c.transferManager.isSession(session)) return Result.success()
                    if (created != null &&
                        c.transfers.pendingComments.value.none { it.localId == p.localId }
                    ) {
                        // Deleted by the user while the POST was in flight: undo best-effort.
                        dev.finalish.core.util.runCatchingCancellable { c.repository.deleteComment(p.accountId, created.id) }
                    }
                    if (c.transferManager.isSession(session)) c.transfers.removePending(p.localId)
                }
                .onFailure { err ->
                    if (!c.transferManager.isSession(session)) return Result.success()
                    // Only a refusal of the comment itself drops it; 401 (sign-in), 408 and 429 are worth retrying.
                    if (err is retrofit2.HttpException && err.code() in PERMANENT_REJECTIONS) {
                        c.transfers.removePending(p.localId)
                    } else failed = true
                }
        }
        return if (failed) Result.retry() else Result.success()
    }

    /** True when the file already has a matching top-level comment created by us since [since] (less clock skew). */
    private suspend fun alreadyPosted(p: PendingComment, since: Long): Boolean {
        val earliest = since - CLOCK_SKEW_MS
        val myUserId = dev.finalish.core.util.runCatchingCancellable {
            c.repository.cachedMe()?.id ?: c.repository.me().id
        }.getOrNull()
        var after: String? = null
        var pages = 0
        do {
            val page = c.api.comments(p.accountId, p.fileId, after = after)
            val match = page.data.any { comment ->
                isSamePostedComment(comment, p.draft, myUserId, earliest)
            }
            if (match) return true
            after = page.links?.next?.let { next ->
                runCatching { (if (next.startsWith("http")) next else "https://x$next").toUri().getQueryParameter("after") }.getOrNull()
            }
        } while (after != null && ++pages < 20)
        return false
    }

    private companion object {
        val PERMANENT_REJECTIONS = setOf(400, 403, 404, 410, 422)
        const val CLOCK_SKEW_MS = 5 * 60_000L
    }
}

/**
 * True when [comment] on Frame.io matches an offline [draft] we already tried to send:
 * same normalised text, created at or after [earliestMs], by [myUserId] (when both IDs are known),
 * and at the same frame (±1 frame tolerance) and page.
 */
internal fun isSamePostedComment(
    comment: dev.finalish.core.model.Comment,
    draft: dev.finalish.core.data.CommentDraft,
    myUserId: String?,
    earliestMs: Long,
): Boolean {
    if (!sameCommentText(comment.text, draft.text)) return false
    val createdMs = comment.createdAt?.let {
        runCatching { java.time.OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull()
    } ?: return false
    if (createdMs < earliestMs) return false
    val ownerId = comment.owner?.id
    if (myUserId != null && ownerId != null && ownerId != myUserId) return false
    val postedFrame = comment.frame
        ?: (comment.timestamp as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.let { p -> p.content.toDoubleOrNull()?.let { kotlin.math.round(it).toInt() } }
    if (draft.frame != null) {
        if (postedFrame == null || kotlin.math.abs(postedFrame - draft.frame) > 1) return false
    } else if (postedFrame != null || comment.timecode != null) {
        return false
    }
    if (draft.page != comment.page) return false
    return true
}

/**
 * True when [posted] (a comment's text as Frame.io returns it) is [sent] as the app sent it.
 * Frame.io may tidy the text it stores: trim it, turn line breaks into `\r\n` or `\n`, collapse
 * or replace spaces (non-breaking, zero-width space), or recompose accents. Those differences are
 * ignored; anything a person would read as different (words, punctuation, letter case,
 * mentions) still counts, so a genuinely different comment is never taken for the sent one.
 */
internal fun sameCommentText(posted: String?, sent: String): Boolean =
    posted != null && normalizeCommentText(posted) == normalizeCommentText(sent)

// Only characters with no meaning of their own: ZWJ (U+200D, emoji sequences) and ZWNJ (U+200C,
// Persian and Indic scripts) change what a reader sees, so they are kept.
private val INVISIBLE_CHARS = Regex("[\\u200B\\u2060\\uFEFF]")
private val ANY_WHITESPACE = Regex("[\\s\\u00A0\\u2007\\u202F]+")

private fun normalizeCommentText(text: String): String =
    java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC)
        .replace(INVISIBLE_CHARS, "")
        .replace(ANY_WHITESPACE, " ")
        .trim()

/**
 * Follows an "Import from link": Frame.io downloads the file itself, so the phone only
 * asks how it's going until it's complete or failed. Runs for a few minutes, then
 * hands over to a later run so long imports don't hold a worker.
 */
class ImportWatchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val c = FinalishApp.container(context)

    override suspend fun doWork(): Result {
        c.transfers.awaitLoaded()
        val session = c.transferManager.session()
        val uploadId = inputData.getString(UploadWorker.KEY_UPLOAD) ?: return Result.failure()
        return c.transferManager.sessionWork { run(uploadId, session) }
    }

    private suspend fun run(uploadId: String, session: Int): Result {
        val item = c.transfers.upload(uploadId) ?: return Result.success()
        val fileId = item.remoteFileId ?: return Result.failure()
        if (item.state != TransferState.Running) return Result.success()
        val until = System.currentTimeMillis() + WATCH_MS
        while (System.currentTimeMillis() < until) {
            if (!c.transferManager.isSession(session)) return Result.success()
            val status = dev.finalish.core.util.runCatchingCancellable { c.api.fileStatus(item.accountId, fileId).data }.getOrNull()
            if (!c.transferManager.isSession(session)) return Result.success()
            when {
                status?.uploadComplete == true -> {
                    c.repository.invalidateFolder(item.accountId, item.folderId)
                    c.transfers.updateUpload(uploadId) { it.copy(state = TransferState.Done, error = null) }
                    val projectId = dev.finalish.core.util.runCatchingCancellable { c.repository.folder(item.accountId, item.folderId).projectId }.getOrDefault("")
                    if (c.transferManager.isSession(session)) {
                        c.activityWatch.watchUpload(item.accountId, projectId, fileId, item.name)
                        dev.finalish.core.notify.ActivityWatch.checkAfterUpload(applicationContext)
                    }
                    return Result.success()
                }
                status?.uploadFailed == true -> {
                    c.transfers.updateUpload(uploadId) {
                        it.copy(state = TransferState.Failed, error = applicationContext.getString(R.string.core_transfer_import_failed))
                    }
                    return Result.success()
                }
            }
            if (c.transfers.upload(uploadId)?.state != TransferState.Running) return Result.success() // cancelled
            kotlinx.coroutines.delay(POLL_MS)
        }
        if (!c.transferManager.isSession(session)) return Result.success()
        // Still importing: give up after a day, else look again shortly.
        if (System.currentTimeMillis() - item.createdAt > GIVE_UP_MS) {
            c.transfers.updateUpload(uploadId) { it.copy(state = TransferState.Failed, error = applicationContext.getString(R.string.core_transfer_import_timeout)) }
            return Result.success()
        }
        c.transferManager.watchImport(uploadId, delayMs = 30_000)
        return Result.success()
    }

    companion object {
        const val POLL_MS = 5_000L
        const val WATCH_MS = 8 * 60_000L
        const val GIVE_UP_MS = 24 * 60 * 60_000L
    }
}

/** Worth another attempt: network trouble, or Frame.io briefly failing or rate limiting. */
/** A small JPEG of an image or video's first frame, for Transfers once the file itself is gone. */
private fun saveThumbnail(source: File, mimeType: String, target: File): File? = runCatching {
    val bitmap = when {
        mimeType.startsWith("image/") -> {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(source.path, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 320) sample *= 2
            android.graphics.BitmapFactory.decodeFile(source.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
        }
        mimeType.startsWith("video/") -> android.media.MediaMetadataRetriever().run {
            try {
                setDataSource(source.path)
                getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { frame ->
                    val scale = 320f / maxOf(frame.width, frame.height)
                    if (scale >= 1f) frame
                    else frame.scale((frame.width * scale).toInt().coerceAtLeast(1), (frame.height * scale).toInt().coerceAtLeast(1))
                        .also { frame.recycle() }
                }
            } finally {
                release()
            }
        }
        else -> null
    } ?: return@runCatching null
    target.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }
    bitmap.recycle()
    target
}.getOrNull()

/** One stacking request at a time across uploads: a merged folder can finish dozens together. */
private val stackGate = kotlinx.coroutines.sync.Mutex()

/**
 * Moves an uploaded file into the target's version stack, or stacks the target file with it.
 * Rate limits and network drops are retried with a growing wait (5 s up to a minute, ~2.5 min
 * in all) on top of the HTTP client's own short retries; server errors wait at least 30 s. Returns the error if it still failed.
 */
internal suspend fun stackUpload(context: Context, item: UploadItem, targetId: String, uploadedId: String): Throwable? {
    val c = FinalishApp.container(context)
    var wait = 5_000L
    repeat(STACK_ATTEMPTS) { attempt ->
        val result = stackGate.withLock {
            dev.finalish.core.util.runCatchingCancellable {
                if (item.stackOntoType == "version_stack") {
                    c.api.move(item.accountId, "files", uploadedId, kotlinx.serialization.json.buildJsonObject {
                        put("data", kotlinx.serialization.json.buildJsonObject { put("parent_id", kotlinx.serialization.json.JsonPrimitive(targetId)) })
                    })
                    c.repository.invalidateFolder(item.accountId, targetId)
                } else {
                    c.repository.stackVersions(item.accountId, item.folderId, listOf(targetId, uploadedId))
                }
                c.repository.invalidateFolder(item.accountId, item.folderId)
            }
        }
        val e = result.exceptionOrNull() ?: return null
        if (!e.isTransient() || attempt == STACK_ATTEMPTS - 1) return e
        // A server error: Frame.io asks for at least 30 s, with jitter, before trying again.
        if (e is retrofit2.HttpException && e.code() >= 500) wait = maxOf(wait, 30_000L)
        kotlinx.coroutines.delay(wait + (Math.random() * wait / 4).toLong())
        wait = (wait * 2).coerceAtMost(60_000)
    }
    return null
}

private const val STACK_ATTEMPTS = 5
