package dev.finalish.core.transfer

import dev.finalish.core.network.FrameioApi
import dev.finalish.core.util.runCatchingCancellable
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Where the file a local upload created stands on Frame.io. */
internal enum class RemoteUpload {
    /** Every part arrived: the file is there, and may already have comments. */
    Complete,
    /** Still waiting for parts. */
    Incomplete,
    /** No longer there (deleted on Frame.io, or never finished being created). */
    Gone,
}

/**
 * Asks Frame.io how the upload of [fileId] stands. Throws when it can't tell (offline, server
 * error, rate limit, no access, or an answer without `upload_complete`): the caller must then
 * leave the file alone, as it may be complete.
 */
internal suspend fun FrameioApi.remoteUpload(account: String, fileId: String): RemoteUpload =
    try {
        when (fileStatus(account, fileId).data.uploadComplete) {
            true -> RemoteUpload.Complete
            false -> RemoteUpload.Incomplete
            // An IOException: worth retrying later, like a network drop.
            null -> throw IOException("Upload status unknown")
        }
    } catch (e: retrofit2.HttpException) {
        if (e.code() == 404 || e.code() == 410) RemoteUpload.Gone else throw e
    }

/**
 * Deletes a half-uploaded file left on Frame.io, but only once Frame.io says it is incomplete: a
 * file whose last part went through before the app could note it (killed in between) is kept,
 * with any comments made on it since. [mayDelete] is asked right before the DELETE (e.g. the
 * session that cancelled is still the signed-in one). Returns what was found; throws like
 * [remoteUpload] when that is unknown, and then nothing is deleted.
 */
internal suspend fun FrameioApi.discardIfIncomplete(
    account: String,
    fileId: String,
    mayDelete: () -> Boolean = { true },
): RemoteUpload {
    val found = remoteUpload(account, fileId)
    if (found == RemoteUpload.Incomplete && mayDelete()) runCatchingCancellable { delete(account, "files", fileId) }
    return found
}

/**
 * The Frame.io file an earlier attempt of this upload created whose part URLs can no longer be
 * used (too old, or rejected), or null when there is none or it can still be resumed.
 */
internal fun UploadItem.staleRemoteFile(now: Long): String? =
    remoteFileId?.takeIf { partUrls != null && !canResume(now) }

/** The part URLs of the file already created on Frame.io are still fresh enough to carry on with. */
internal fun UploadItem.canResume(now: Long): Boolean =
    partUrls != null && remoteFileId != null &&
        partsCreatedAt?.let { now - it < UploadWorker.RESUME_WINDOW_MS } == true

/**
 * Before an upload that can't resume starts over: returns the file an earlier attempt left
 * ([staleRemoteFile]) when every part of it already went through (killed before noting it), so
 * the upload finishes with it instead; deletes it when incomplete. Throws when Frame.io can't
 * tell, and then nothing is deleted (the upload retries).
 */
internal suspend fun FrameioApi.completedStaleFile(item: UploadItem, now: Long, mayDelete: () -> Boolean): String? {
    val stale = item.staleRemoteFile(now) ?: return null
    return stale.takeIf { discardIfIncomplete(item.accountId, stale, mayDelete) == RemoteUpload.Complete }
}

/** Storage accepted every part of the file on Frame.io: only noting it as done is left. */
internal val UploadItem.allPartsSent: Boolean
    get() = partUrls?.indices?.all { it in doneParts } == true

/** A run of [UploadWorker] may write to the upload: it is the one in charge (see TransferManager.enqueueUpload). */
internal fun UploadItem.ownedBy(runId: String): Boolean = workId == null || workId == runId

/**
 * The run of one attempt of WorkManager request [requestId]: each attempt (a retry, or a run again
 * after the system stopped it) has its own, so an earlier attempt still finishing a part can't write
 * into a later one (which may have created a new file on Frame.io).
 */
internal fun uploadRunId(requestId: String, attempt: Int): String = "$requestId#$attempt"

/**
 * Attempt [attempt] of request [requestId] takes upload [id] over, when the request still has it (as
 * claimQueued left it, or an earlier attempt of the same request) and it is neither done nor
 * cancelled. From then on only this attempt may write. Never taken back by an earlier attempt that
 * gets here late (WorkManager counts every start of a request, retries, system stops and process
 * death included, so a later attempt always has a higher number), nor by one already [stopped]:
 * the later attempt that has it would otherwise find it gone and leave it queued with no run.
 * The upload as taken over, or null.
 */
internal fun TransferStore.adoptRun(id: String, requestId: String, attempt: Int, stopped: () -> Boolean = { false }): UploadItem? {
    val runId = uploadRunId(requestId, attempt)
    var adopted: UploadItem? = null
    val ok = updateUploadIf(
        id,
        mine = {
            val w = it.workId
            val laterThanOwner = w == null || w == requestId ||
                (w.startsWith("$requestId#") && (w.removePrefix("$requestId#").toIntOrNull() ?: Int.MAX_VALUE) < attempt)
            laterThanOwner && !stopped() &&
                it.state != TransferState.Done && it.state != TransferState.Cancelled
        },
    ) { it.copy(workId = runId).also { a -> adopted = a } }
    return adopted.takeIf { ok }
}

/** Parts [UploadWorker] sends at the same time (see [sendParts]). */
internal const val MAX_PARTS_IN_FLIGHT = 3

/**
 * The run sending an upload must stop: it no longer owns the upload (cancelled, retried by a newer
 * run, cleared by a sign-out) or WorkManager stopped it. Nothing more is sent nor written.
 */
internal class UploadStopped : IOException("Upload stopped")

/**
 * Sends [parts] with [send]: up to [MAX_PARTS_IN_FLIGHT] at a time when [parallel], else one after
 * the other. [keepGoing] is checked before each part starts: once it is false, no further part
 * starts and [UploadStopped] ends the whole send (parts waiting for their turn are dropped). A
 * cancel can then only see the parts already under way land, never new ones, however late
 * WorkManager stops the run. [send] should itself stop mid-part on [keepGoing] (see putPart).
 */
internal suspend fun <P> sendParts(parts: List<P>, parallel: Boolean, keepGoing: () -> Boolean, send: suspend (P) -> Unit) {
    // Set before a failed part gives its turn back, so the part waiting for that turn doesn't start
    // in the instant before the failure cancels the others.
    val failed = java.util.concurrent.atomic.AtomicBoolean()
    suspend fun start(part: P) {
        // A part that failed cancels the others (their calls too): those waiting for their turn don't start.
        currentCoroutineContext().ensureActive()
        // A cancellation, not a failure: the failed part's own error is the one that surfaces.
        if (failed.get()) throw kotlinx.coroutines.CancellationException("Another part failed")
        if (!keepGoing()) throw UploadStopped()
        try {
            send(part)
        } catch (t: Throwable) {
            failed.set(true)
            throw t
        }
    }
    if (parallel) {
        val gate = Semaphore(MAX_PARTS_IN_FLIGHT)
        coroutineScope {
            parts.map { part -> async(Dispatchers.IO) { gate.withPermit { start(part) } } }.awaitAll()
        }
    } else {
        withContext(Dispatchers.IO) {
            for (part in parts) {
                ensureActive()
                start(part)
            }
        }
    }
}

/**
 * A run [runId] of [UploadWorker] may (still) work on the upload: it owns it, and the upload is
 * neither done (its file is on Frame.io: sending it again would make a duplicate) nor cancelled.
 */
internal fun UploadItem.workableBy(runId: String): Boolean =
    ownedBy(runId) && state != TransferState.Done && state != TransferState.Cancelled

/**
 * A run [runId] that failed or was stopped notes the upload as [state] (Queued to retry, or
 * Failed), only while [workableBy] holds: a done upload stays done (a stop while finishing it,
 * after it was marked done, must not send it again), a cancelled one stays cancelled, and one
 * owned by a newer run is left to that run. True when it did.
 */
internal fun TransferStore.noteStopped(id: String, runId: String, state: TransferState, error: String? = null): Boolean =
    updateUploadIf(id, mine = { it.workableBy(runId) }) { it.copy(state = state, error = error) }

/**
 * Notes that part [index] of the file [remoteId] was accepted, only while run [runId] may still work
 * on the upload and the upload is still sending that file: a run that lost it, or an earlier attempt
 * whose file a later one replaced, writes nothing. True when it did.
 */
internal fun TransferStore.notePart(id: String, runId: String, remoteId: String, index: Int, doneBytes: Long): Boolean =
    updateUploadIf(id, mine = { it.sending(runId, remoteId) }) {
        it.copy(doneParts = (it.doneParts + index).distinct(), doneBytes = doneBytes)
    }

/** Run [runId] may still write about sending the file [remoteId] (parts, progress). */
internal fun UploadItem.sending(runId: String, remoteId: String): Boolean = workableBy(runId) && remoteFileId == remoteId

/** Start of the [UploadItem.workId] between queueing and enqueueing an upload: no run owns it. */
internal const val PENDING_UPLOAD_WORK = "pending:"

/** An upload just added, never queued nor cancelled since. */
internal val freshUpload: (UploadItem) -> Boolean = { it.state == TransferState.Queued && it.workId == null }

/** An upload the user may send again ("Retry", "Resume"). */
internal val retryableUpload: (UploadItem) -> Boolean = { it.state == TransferState.Failed || it.state == TransferState.Cancelled }

/**
 * Shows upload [id] as queued and takes it from any run (a run still stopping after a cancel, then
 * a retry, no longer owns it), only when [from] holds for it at that instant and it is not done:
 * checked and changed in one step, so a late cancel check noting it done (see discardCancelledUpload)
 * is never turned back into a new upload, a duplicate. Returns the unique token it leaves (only
 * [claimQueued] with it hands the upload to the new run), or null when nothing was queued.
 */
internal fun TransferStore.markQueued(id: String, from: (UploadItem) -> Boolean): String? {
    val pending = PENDING_UPLOAD_WORK + UUID.randomUUID()
    val applied = updateUploadIf(id, mine = { it.state != TransferState.Done && from(it) }) {
        it.copy(state = TransferState.Queued, error = null, workId = pending)
    }
    return pending.takeIf { applied }
}

/**
 * Hands upload [id] to the WorkManager request [workId], only when it is still queued with the
 * token [pending] from [markQueued]: checked and changed in one step, so a cancel (or a newer
 * queueing) in between wins and nothing is started. True when the request should be enqueued.
 */
internal fun TransferStore.claimQueued(id: String, pending: String, workId: String): Boolean =
    updateUploadIf(id, mine = { it.state == TransferState.Queued && it.workId == pending }) { it.copy(workId = workId) }

/** Start of the [UploadItem.workId] a cancel leaves: no run owns the upload any more. */
internal const val CANCELLED_WORK = "cancelled:"

/** What [markCancelled] stopped. */
internal data class CancelledUpload(
    /** The upload as it was just before. */
    val item: UploadItem,
    /** The [UploadItem.workId] the cancel left: the upload is untouched since while it still has it. */
    val token: String,
    /**
     * The half-made file the upload left on Frame.io, if any (a local upload only). Parts still in
     * flight may complete it after all, whatever the upload noted (a part accepted just before the
     * app was killed may not be noted): see [discardCancelledUpload].
     */
    val remoteFileId: String?,
) {
    /** What to check on Frame.io later (see [discardCancelledUpload]), or null when nothing. */
    fun discard(): PendingDiscard? = remoteFileId?.let { PendingDiscard(item.id, item.accountId, it, token, System.currentTimeMillis()) }
}

/**
 * Cancels upload [id], decided on the upload as it is at that instant (a run finishing at the
 * same moment can't slip in between): only one still queued or running, and not one whose parts
 * all went through (it is being noted as done, and its file is complete). The upload then belongs
 * to no run, so a run still stopping can't mark it done or queued again; its half-made file on
 * Frame.io is forgotten, so a later Retry starts over and never resumes into it. Null when there
 * was nothing to cancel.
 */
internal fun TransferStore.markCancelled(id: String): CancelledUpload? {
    val token = CANCELLED_WORK + UUID.randomUUID()
    var before: UploadItem? = null
    val applied = updateUploadIf(
        id,
        mine = { (it.state == TransferState.Queued || it.state == TransferState.Running) && !it.allPartsSent },
    ) { item ->
        before = item
        val remote = item.remoteFileId?.takeIf { item.remoteSource == null }
        item.copy(
            state = TransferState.Cancelled,
            workId = token,
            remoteFileId = if (remote != null) null else item.remoteFileId,
            partUrls = if (remote != null) null else item.partUrls,
            partsCreatedAt = if (remote != null) null else item.partsCreatedAt,
            doneParts = if (remote != null) emptyList() else item.doneParts,
        )
    }
    val item = before?.takeIf { applied } ?: return null
    return CancelledUpload(item = item, token = token, remoteFileId = item.remoteFileId?.takeIf { item.remoteSource == null })
}

/**
 * Shows upload [id] as done as [remoteId], only when [mine] holds for it at that instant and it is
 * not done already: true for one caller only, so what follows an upload (watch, stack) runs once.
 */
internal fun TransferStore.markDone(id: String, remoteId: String, mine: (UploadItem) -> Boolean): Boolean =
    updateUploadIf(id, mine = { it.state != TransferState.Done && mine(it) }) {
        it.copy(state = TransferState.Done, doneBytes = it.totalBytes, remoteFileId = remoteId, partUrls = null, error = null)
    }

/**
 * After a cancel (and a grace period, see TransferManager.cancelUpload), removes the half-made file
 * [discard] names once Frame.io says it is incomplete. When the file turns out complete (every part
 * went through first), it is kept and, if the upload is still as the cancel left it, [complete]
 * finishes the upload with it (its argument marks it done; false when it was retried or cancelled
 * again meanwhile). Nothing is asked nor deleted once [discard] is no longer saved in [store]
 * (signed out: TransferStore.clearAll), and [mayDelete] is asked right before the DELETE too;
 * nor asked about (the discard is settled) or deleted while an upload still names the file.
 * Returns false when Frame.io can't tell (offline, server error): the file is left alone, to be
 * asked again later; true when settled (a stray incomplete file is better than deleting a finished one).
 */
internal suspend fun discardCancelledUpload(
    api: FrameioApi,
    store: TransferStore,
    discard: PendingDiscard,
    mayDelete: () -> Boolean = { true },
    complete: suspend (item: UploadItem, markDone: () -> Boolean) -> Unit = { _, markDone -> markDone() },
): Boolean {
    val current = { store.pendingDiscard(discard.token) != null && mayDelete() }
    if (!current()) return true
    // An upload still names the file (e.g. the app was killed before the cancel was saved, and the
    // upload came back queued to resume into it): it is in use, never deleted.
    val unused = { store.uploads.value.none { it.remoteFileId == discard.remoteFileId } }
    // Already in use when the check starts: settled as it is, without asking Frame.io.
    if (!unused()) return true
    val found = runCatchingCancellable { api.discardIfIncomplete(discard.accountId, discard.remoteFileId) { current() && unused() } }
        .getOrElse { return false }
    if (found != RemoteUpload.Complete) return true
    val item = store.upload(discard.uploadId)?.takeIf { it.workId == discard.token } ?: return true
    complete(item) { store.markDone(item.id, discard.remoteFileId) { it.workId == discard.token } }
    return true
}

/**
 * [execute] that gives up as soon as the calling coroutine is cancelled: the call is cancelled
 * (its socket closed), so a part being sent stops mid-way instead of going on to the end. Call it
 * on a dispatcher with other threads (Dispatchers.IO): the cancel runs on one while this one waits.
 */
internal suspend fun okhttp3.Call.executeCancellable(): okhttp3.Response {
    val call = this
    var response: okhttp3.Response? = null
    try {
        return coroutineScope {
            val finished = java.util.concurrent.atomic.AtomicBoolean()
            val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finished.get()) call.cancel()
                }
            }
            try {
                call.execute().also { response = it }
            } finally {
                finished.set(true)
                canceller.cancel()
            }
        }
    } catch (t: Throwable) {
        // Cancelled just as the answer came: coroutineScope throws instead of returning it, so
        // nobody else would close it.
        response?.close()
        throw t
    }
}
