package dev.finalish.core.transfer

import android.app.DownloadManager
import android.app.NotificationManager
import android.content.Context
import android.os.Environment
import dev.finalish.core.notify.privateOnLockscreen
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dev.finalish.FinalishApp
import dev.finalish.R
import dev.finalish.core.data.FrameioRepository
import dev.finalish.core.model.Asset
import dev.finalish.core.util.AppLog
import dev.finalish.core.util.Format
import dev.finalish.core.util.runCatchingCancellable
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import retrofit2.HttpException

/** A folder as found on Frame.io, for "Download" on a folder. */
@Serializable
data class FolderTree(
    val name: String,
    val files: List<RemoteFile> = emptyList(),
    val stacks: List<RemoteStack> = emptyList(),
    val folders: List<FolderTree> = emptyList(),
    val id: String = "",
)

@Serializable
data class RemoteFile(val id: String, val name: String, val size: Long)

/** A version stack; [versions] newest first, as Frame.io lists them. */
@Serializable
data class RemoteStack(val name: String, val versions: List<RemoteFile>, val id: String = "")

/** One file to fetch, at [path] under Download/Finalish/. */
@Serializable
data class PlannedDownload(val fileId: String, val path: String, val size: Long)

data class FolderDownloadSummary(val files: Int, val bytes: Long, val folders: Int, val stacks: Int)

object FolderDownloadPlan {
    /**
     * Where each file goes, starting with the folder's own name. Every name from the server is made
     * one plain path segment; names that clash in a folder (also by case only) get " (2)", " (3)"…
     * A version stack is its newest version, or with [allVersions] a folder named after the stack
     * holding "v1 - name", "v2 - name"… (v1 the oldest).
     */
    fun plan(tree: FolderTree, allVersions: Boolean): List<PlannedDownload> {
        val out = mutableListOf<PlannedDownload>()
        fun walk(node: FolderTree, dir: String) {
            val names = UniqueNames()
            node.folders.forEach { walk(it, "$dir/${names.take(Format.safeFileName(it.name, "folder"))}") }
            node.files.forEach { out += PlannedDownload(it.id, "$dir/${names.take(Format.safeFileName(it.name))}", it.size) }
            node.stacks.forEach { s ->
                val head = s.versions.firstOrNull() ?: return@forEach
                if (!allVersions || s.versions.size == 1) {
                    out += PlannedDownload(head.id, "$dir/${names.take(Format.safeFileName(head.name))}", head.size)
                } else {
                    val stackDir = "$dir/${names.take(Format.safeFileName(s.name.substringBeforeLast('.').ifBlank { s.name }, "versions"))}"
                    val inStack = UniqueNames()
                    s.versions.forEachIndexed { i, v ->
                        val n = s.versions.size - i
                        out += PlannedDownload(v.id, "$stackDir/${inStack.take(Format.safeFileName("v$n - ${v.name}"))}", v.size)
                    }
                }
            }
        }
        walk(tree, Format.safeFileName(tree.name, "folder"))
        return out
    }

    fun summary(tree: FolderTree, allVersions: Boolean): FolderDownloadSummary {
        val plan = plan(tree, allVersions)
        fun folders(t: FolderTree): Int = t.folders.size + t.folders.sumOf { folders(it) }
        fun stacks(t: FolderTree): Int = t.stacks.count { it.versions.isNotEmpty() } + t.folders.sumOf { stacks(it) }
        return FolderDownloadSummary(plan.size, plan.sumOf { it.size }, folders(tree), stacks(tree))
    }

    /** Names already used in one folder, compared without case (shared storage ignores it). */
    private class UniqueNames {
        private val used = HashSet<String>()
        fun take(name: String): String {
            if (used.add(name.lowercase())) return name
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            var i = 2
            while (true) {
                val candidate = name.substring(0, dot) + " ($i)" + name.substring(dot)
                if (used.add(candidate.lowercase())) return candidate
                i++
            }
        }
    }
}

/**
 * Walks [folder] and its subfolders (and the versions of each stack), four requests at a time.
 * [onFound] gets the running count of files found.
 */
suspend fun scanFolder(repo: FrameioRepository, account: String, folder: Asset, onFound: (Int) -> Unit): FolderTree {
    val gate = Semaphore(4)
    val found = AtomicInteger()
    suspend fun walk(id: String, name: String): FolderTree = coroutineScope {
        val children = gate.withPermit { repo.childrenNow(account, id) }
        val files = children.filter { it.isFile }.map { RemoteFile(it.id, it.name, it.fileSize) }
        onFound(found.addAndGet(files.size))
        val stacks = children.filter { it.isVersionStack }.map { s ->
            async {
                val versions = gate.withPermit { repo.versionsNow(account, s.id) }.filter { it.isFile }
                onFound(found.addAndGet(versions.size.coerceAtMost(1)))
                RemoteStack(s.name, versions.map { RemoteFile(it.id, it.name, it.fileSize) }, s.id)
            }
        }
        val folders = children.filter { it.isFolder }.map { f -> async { walk(f.id, f.name) } }
        FolderTree(name, files, stacks.awaitAll(), folders.awaitAll(), id)
    }
    return walk(folder.id, folder.name)
}

/** A queued folder download, saved so a retried run carries on from [next]. */
@Serializable
internal data class FolderDownloadJob(
    val account: String,
    val folderName: String,
    val items: List<PlannedDownload>,
    val allowMetered: Boolean,
    val next: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    /** Its [DeviceDownload] in Transfers. */
    val entryId: String = "",
    /** DownloadManager ids currently in flight (backwards-compatible fallback for older saved jobs). */
    val systemIds: List<Long> = emptyList(),
    /** In-flight DownloadManager id → item mapping, so retries keep exact item details for failures/bytes. */
    val inFlight: Map<Long, PlannedDownload> = emptyMap(),
    /** Runs in a row that ended in a server error with no file handled (see [DownloadLinks.retryLater]). */
    val serverErrors: Int = 0,
) {
    /** [next] is settled (handed to the system, skipped or failed): Frame.io answers again. */
    fun settleNext(): FolderDownloadJob = copy(next = next + 1, serverErrors = 0)

    /** Moves the item at [next] to the end, to ask for its link again after the others. */
    fun postponeNext(): FolderDownloadJob = copy(items = items.filterIndexed { i, _ -> i != next } + items[next])
}

internal val folderJobJson = Json { ignoreUnknownKeys = true }

internal fun folderJobDir(context: Context) = File(context.noBackupFilesDir, "folder-downloads")

/** Writes [job] to [file] atomically via a sibling temp file + rename. */
internal fun writeFolderJobAtomically(file: File, job: FolderDownloadJob) =
    writeTextAtomically(file, folderJobJson.encodeToString(FolderDownloadJob.serializer(), job))

internal fun writeTextAtomically(file: File, text: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, "${file.name}.tmp")
    tmp.writeText(text)
    if (!tmp.renameTo(file)) {
        tmp.copyTo(file, overwrite = true)
        tmp.delete()
    }
}

/** The download link of one file, or why there is none. */
internal sealed interface DownloadLink {
    data class Ready(val url: String) : DownloadLink
    /** Downloads are off for this file, or it's gone: nothing to retry. */
    data object Unavailable : DownloadLink
    /** Frame.io failed to answer for this file only. */
    data object Failed : DownloadLink
}

/** Frame.io answered with server errors for every file asked for. */
internal class LinksUnavailableException(message: String) : Exception(message)

/** Download links for the items of a folder download, fetched in batches just before they're needed. */
internal class DownloadLinks(
    private val repo: FrameioRepository,
    private val account: String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val fetched = HashMap<String, DownloadLink>()
    private var fetchedAt = 0L

    /**
     * The link for `items[index]`. Throws when the batch could not be read at all (offline, 401, 429,
     * [LinksUnavailableException]): no file was refused, so none may be counted as skipped.
     */
    suspend fun linkFor(items: List<PlannedDownload>, index: Int): DownloadLink {
        if (clock() - fetchedAt > TTL_MS) fetched.clear()
        val id = items[index].fileId
        fetched.remove(id)?.let { return it }
        val ids = items.subList(index, (index + BATCH).coerceAtMost(items.size)).map { it.fileId }.distinct()
        val result = repo.filesBulkResult(account, ids, include = "media_links.original")
        if (result.failed.containsAll(ids)) throw LinksUnavailableException("Server error for all ${ids.size} files")
        fetchedAt = clock()
        for (fid in ids) {
            fetched[fid] = result.files[fid]?.mediaLinks?.original?.downloadUrl?.let { DownloadLink.Ready(it) }
                ?: if (fid in result.failed) DownloadLink.Failed else DownloadLink.Unavailable
        }
        return fetched.remove(id) ?: DownloadLink.Unavailable
    }

    companion object {
        private const val BATCH = 20
        private const val TTL_MS = 15 * 60_000L

        /** Runs that end in a server error before the files left are reported as failed. */
        const val MAX_SERVER_RETRIES = 5

        /**
         * Whether the run that failed with [err] is tried again later by WorkManager: always when
         * offline, a few times when Frame.io is failing or limiting requests, never otherwise.
         * [serverErrors]: such runs so far without any progress. A 401 counts as one of them: an ended
         * session stops this work by itself, so here the token couldn't be renewed for now.
         */
        fun retryLater(err: Throwable, serverErrors: Int): Boolean = when {
            err is IOException -> true
            err is LinksUnavailableException || err.isTransient() || (err as? HttpException)?.code() == 401 ->
                serverErrors < MAX_SERVER_RETRIES
            else -> false
        }
    }
}

/**
 * Hands the files of a folder download to the system DownloadManager a few at a time, each with a
 * download link fetched just before, so links don't expire while a big folder waits in the queue.
 * Files whose downloads are off (or that are gone) are skipped and counted in the final notification;
 * files Frame.io fails to answer for are asked for again after the others, then a few times later on,
 * and only then counted as failed, which Transfers offers to retry.
 */
class FolderDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val c = FinalishApp.container(context)
    private val dm = context.getSystemService(DownloadManager::class.java)

    override suspend fun getForegroundInfo(): ForegroundInfo =
        TransferNotifications.foreground(applicationContext, id.hashCode(), inputData.getString(KEY_TITLE).orEmpty(), null, upload = false)

    override suspend fun doWork(): Result {
        // Sign-out deletes saved jobs and bumps the session epoch: run as session work so sign-out
        // cancels and awaits this worker before clearing transfers, and never enqueue or save after.
        c.transfers.awaitLoaded()
        val session = c.transferManager.session()
        val file = File(folderJobDir(applicationContext), inputData.getString(KEY_JOB) ?: return Result.failure())
        return c.transferManager.sessionWork { run(file, session) }
    }

    private suspend fun run(file: File, session: Int): Result {
        var job = runCatching { folderJobJson.decodeFromString(FolderDownloadJob.serializer(), file.readText()) }.getOrNull()
            ?: return Result.failure()
        entryId = job.entryId.takeIf { it.isNotEmpty() && c.transfers.deviceDownload(it) != null }
        jobFile = file.name
        // Cancelled by the user: its entry says so and its saved job is gone (see cancelDeviceDownload).
        fun current() = c.transferManager.isSession(session) && file.exists() &&
            (entryId == null || c.transfers.deviceDownload(entryId!!)?.let(::mine) == true)
        if (!current()) return Result.failure()
        // Carry over any DownloadManager IDs still in flight from an earlier retried attempt so
        // sign-out can cancel them and we don't duplicate or lose track of failed items.
        val inFlight = LinkedHashMap<Long, PlannedDownload?>()
        job.inFlight.forEach { (dmId, item) -> inFlight[dmId] = item }
        job.systemIds.forEach { dmId -> inFlight.putIfAbsent(dmId, null) }
        fun syncJob(base: FolderDownloadJob = job): FolderDownloadJob = base.copy(
            failed = base.failed + failedCount,
            systemIds = inFlight.keys.toList(),
            inFlight = inFlight.mapNotNull { (k, v) -> v?.let { k to it } }.toMap(),
        ).also {
            failedCount = 0
            job = it
        }
        fun save() {
            if (current()) runCatching { writeFolderJobAtomically(file, syncJob()) }
        }
        c.transfers.deviceDownload(entryId.orEmpty())?.let { e ->
            saved = e.saved; failedItems = e.failedItems.toMutableList(); savedBytes = e.savedBytes
        }
        track(session, inFlight, persist = true) { it.copy(state = TransferState.Running, error = null) }
        var lastNotify = 0L
        suspend fun progress(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (!force && now - lastNotify < NOTIFY_INTERVAL_MS) return
            lastNotify = now
            runCatchingCancellable {
                setForeground(
                    TransferNotifications.foreground(
                        applicationContext, id.hashCode(), job.folderName, job.next.toFloat() / job.items.size.coerceAtLeast(1), upload = false,
                        detail = applicationContext.resources.getQuantityString(R.plurals.core_folder_download_progress, job.items.size, job.next, job.items.size),
                        workId = id, downloadId = entryId,
                    ),
                )
            }
        }
        try {
            progress(force = true)
            val links = DownloadLinks(c.repository, job.account)
            // Files at the end of the list Frame.io failed to answer for in this run.
            var postponed = 0
            while (job.next < job.items.size) {
                if (!current()) {
                    if (inFlight.isNotEmpty()) cancelSystemDownloads(applicationContext, inFlight.keys.toList())
                    return Result.failure()
                }
                if (waitForRoom(inFlight, session, current = ::current, onInFlightChanged = ::save)) {
                    if (inFlight.isNotEmpty()) cancelSystemDownloads(applicationContext, inFlight.keys.toList())
                    return Result.failure()
                }
                val item = job.items[job.next]
                val link = runCatchingCancellable {
                    // Only the postponed ones are left: wait before asking for them again.
                    if (job.items.size - job.next <= postponed) throw LinksUnavailableException("Server error for $postponed files")
                    links.linkFor(job.items, job.next)
                }.getOrElse { err ->
                    if (!current()) {
                        if (inFlight.isNotEmpty()) cancelSystemDownloads(applicationContext, inFlight.keys.toList())
                        return Result.failure()
                    }
                    // Persist current progress, failed count & in-flight items and let WorkManager retry later.
                    if (DownloadLinks.retryLater(err, job.serverErrors)) {
                        if (err !is IOException) job = job.copy(serverErrors = job.serverErrors + 1)
                        save()
                        track(session, inFlight, persist = true) { it.copy(state = TransferState.Queued) }
                        return Result.retry()
                    }
                    AppLog.w("Folder download stopped asking for links: ${err.javaClass.simpleName}")
                    null
                }
                if (!current()) {
                    if (inFlight.isNotEmpty()) cancelSystemDownloads(applicationContext, inFlight.keys.toList())
                    return Result.failure()
                }
                job = if (link == null) {
                    // No use asking for the rest now: all of them can be retried from Transfers.
                    val left = job.items.drop(job.next)
                    failedCount += left.size
                    failedItems += left
                    syncJob(job.copy(next = job.items.size))
                } else if (link is DownloadLink.Failed) {
                    postponed++
                    job.postponeNext()
                } else if (link !is DownloadLink.Ready) {
                    skippedNow++
                    syncJob(job.settleNext().copy(skipped = job.skipped + 1))
                } else {
                    val dmId = try {
                        dm.enqueue(
                            DownloadManager.Request(link.url.toUri())
                                .setTitle(applicationContext.getString(R.string.core_notify_public_transfer))
                                .setAllowedOverMetered(job.allowMetered)
                                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Finalish/${item.path}"),
                        )
                    } catch (err: CancellationException) {
                        throw err
                    } catch (err: IOException) {
                        save()
                        track(session, inFlight, persist = true) { it.copy(state = TransferState.Queued) }
                        return Result.retry()
                    } catch (err: RuntimeException) {
                        // DownloadManager can fail with IllegalStateException / SecurityException /
                        // IllegalArgumentException: stop in-flight downloads and fail cleanly.
                        if (inFlight.isNotEmpty()) cancelSystemDownloads(applicationContext, inFlight.keys.toList())
                        inFlight.clear()
                        if (c.transferManager.isSession(session)) {
                            file.delete()
                            track(session, inFlight, persist = true) {
                                it.copy(
                                    state = TransferState.Failed,
                                    error = err.message ?: applicationContext.getString(R.string.core_error_generic),
                                    systemIds = emptyList(),
                                )
                            }
                        }
                        return Result.failure()
                    }
                    if (!current()) {
                        cancelSystemDownloads(applicationContext, inFlight.keys.toList() + dmId)
                        return Result.failure()
                    }
                    inFlight[dmId] = item
                    syncJob(job.settleNext())
                }
                save()
                track(session, inFlight, persist = true) { it }
                progress()
            }
            // Wait for the last ones too, to count failures in the summary.
            while (inFlight.isNotEmpty()) {
                if (waitForRoom(inFlight, session, room = 1, current = ::current, onInFlightChanged = ::save)) {
                    if (inFlight.isNotEmpty()) cancelSystemDownloads(applicationContext, inFlight.keys.toList())
                    return Result.failure()
                }
            }
        } catch (e: CancellationException) {
            if (entryId != null && current()) {
                // Stopped by the system (Wi-Fi lost, time limit): WorkManager runs it again when it can,
                // from here. The files in flight are the system's own downloads and wait by themselves.
                save()
                track(session, inFlight, persist = true) { it.copy(state = TransferState.Queued) }
            } else {
                // Cancelled from the notification or Transfers, or signed out: stop unfinished downloads.
                if (inFlight.isNotEmpty()) cancelSystemDownloads(applicationContext, inFlight.keys.toList())
                if (c.transferManager.isSession(session)) file.delete()
            }
            throw e
        }
        if (!current()) return Result.failure()
        val finalJob = syncJob()
        file.delete()
        track(session, inFlight, persist = true) { it.copy(state = TransferState.Done, doneBytes = savedBytes, systemIds = emptyList()) }
        notifyDone(finalJob)
        return Result.success()
    }

    private var failedCount = 0
    private var entryId: String? = null
    private var jobFile = ""

    /** Whether [entry] still belongs to this run: not cancelled, nor restarted with "Retry" since. */
    private fun mine(entry: DeviceDownload): Boolean =
        entry.state != TransferState.Cancelled && (entry.jobFile == null || entry.jobFile == jobFile)

    private var saved = 0
    private var skippedNow = 0
    private var savedBytes = 0L
    private var failedItems = mutableListOf<PlannedDownload>()

    /** Mirrors this run's counts and active [inFlight] system IDs into Transfers. */
    private fun track(
        session: Int,
        inFlight: Map<Long, PlannedDownload?>,
        persist: Boolean = true,
        block: (DeviceDownload) -> DeviceDownload,
    ) {
        if (!c.transferManager.isSession(session)) return
        val id = entryId ?: return
        val ids = inFlight.keys.toList()
        c.transfers.updateDeviceDownload(id, persist = persist) {
            if (!mine(it)) it else block(
                it.copy(
                    saved = saved,
                    skipped = it.skipped + skippedNow,
                    failed = failedItems.size,
                    failedItems = failedItems.toList(),
                    savedBytes = savedBytes,
                    systemIds = ids,
                ),
            )
        }
        skippedNow = 0
    }

    /**
     * Waits until fewer than [room] of this run's downloads are still pending or running.
     * Returns true if the session ended or the job file was removed while waiting.
     */
    private suspend fun waitForRoom(
        inFlight: MutableMap<Long, PlannedDownload?>,
        session: Int,
        room: Int = MAX_IN_FLIGHT,
        current: () -> Boolean,
        onInFlightChanged: () -> Unit,
    ): Boolean {
        while (true) {
            if (!current()) return true
            var moving = 0L
            var changed = false
            if (inFlight.isNotEmpty()) {
                dm.query(DownloadManager.Query().setFilterById(*inFlight.keys.toLongArray()))?.use { cur ->
                    val idCol = cur.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
                    val statusCol = cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                    val soFarCol = cur.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                    val totalCol = cur.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                    val listed = HashSet<Long>()
                    while (cur.moveToNext()) {
                        val dmId = cur.getLong(idCol)
                        listed += dmId
                        if (dmId !in inFlight) continue
                        val item = inFlight[dmId]
                        when (cur.getInt(statusCol)) {
                            DownloadManager.STATUS_SUCCESSFUL -> {
                                saved++
                                savedBytes += item?.size ?: if (totalCol >= 0) cur.getLong(totalCol).coerceAtLeast(0) else 0L
                                inFlight -= dmId
                                changed = true
                            }
                            DownloadManager.STATUS_FAILED -> {
                                failedCount++
                                item?.let { failedItems += it }
                                inFlight -= dmId
                                changed = true
                            }
                            else -> moving += cur.getLong(soFarCol).coerceAtLeast(0)
                        }
                    }
                    // Removed by the user from the system's download list: counted as failed, so it can be retried.
                    (inFlight.keys - listed).forEach { gone ->
                        failedCount++
                        inFlight[gone]?.let { failedItems += it }
                        inFlight -= gone
                        changed = true
                    }
                }
            }
            if (changed) onInFlightChanged()
            // Only persist to disk when an item completed/failed or systemIds changed, not on pure byte ticks.
            track(session, inFlight, persist = changed) { it.copy(doneBytes = savedBytes + moving) }
            if (inFlight.size < room) return false
            delay(1_500)
        }
    }

    private fun notifyDone(job: FolderDownloadJob) {
        val ctx = applicationContext
        val res = ctx.resources
        val sent = job.items.size - job.skipped - job.failed
        val text = listOfNotNull(
            res.getQuantityString(R.plurals.core_folder_download_saved, sent, sent, Format.safeFileName(job.folderName, "folder")),
            job.skipped.takeIf { it > 0 }?.let { res.getQuantityString(R.plurals.core_folder_download_skipped, it, it) },
            job.failed.takeIf { it > 0 }?.let { res.getQuantityString(R.plurals.core_folder_download_failed, it, it) },
        ).joinToString(" · ")
        TransferNotifications.ensureChannel(ctx)
        val n = NotificationCompat.Builder(ctx, TransferNotifications.CHANNEL)
            .privateOnLockscreen(ctx, TransferNotifications.CHANNEL, R.string.core_notify_public_transfer)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(ctx.getString(R.string.core_folder_download_done, job.folderName))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(id.toString(), 0, n) }
    }

    companion object {
        const val KEY_JOB = "job"
        const val KEY_TITLE = "title"
        private const val MAX_IN_FLIGHT = 3
        private const val NOTIFY_INTERVAL_MS = 700L
    }
}
