package dev.finalish.core.transfer

import dev.finalish.core.network.FrameioApi
import dev.finalish.core.util.runCatchingCancellable
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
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
internal suspend fun FrameioApi.completedStaleFile(item: UploadItem, now: Long): String? {
    val stale = item.staleRemoteFile(now) ?: return null
    return stale.takeIf { discardIfIncomplete(item.accountId, stale) == RemoteUpload.Complete }
}

/** Storage accepted every part of the file on Frame.io: only noting it as done is left. */
internal val UploadItem.allPartsSent: Boolean
    get() = partUrls?.indices?.all { it in doneParts } == true

/** A run of [UploadWorker] may write to the upload: it is the one in charge (see TransferManager.enqueueUpload). */
internal fun UploadItem.ownedBy(runId: String): Boolean = workId == null || workId == runId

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
internal suspend fun <P> sendParts(parts: List<P>, parallel: Boolean, keepGoing: () -> Boolean, send: (P) -> Unit) {
    fun start(part: P) {
        if (!keepGoing()) throw UploadStopped()
        send(part)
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

/** Start of the [UploadItem.workId] between queueing and enqueueing an upload: no run owns it. */
internal const val PENDING_UPLOAD_WORK = "pending:"

/**
 * Shows upload [id] as queued and takes it from any run (a run still stopping after a cancel, then
 * a retry, no longer owns it). Returns the unique token it leaves: only [claimQueued] with it hands
 * the upload to the new run.
 */
internal fun TransferStore.markQueued(id: String): String {
    val pending = PENDING_UPLOAD_WORK + UUID.randomUUID()
    updateUpload(id) { it.copy(state = TransferState.Queued, error = null, workId = pending) }
    return pending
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
)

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

/** Shows upload [id] as done as [remoteId], only when [mine] holds for it at that instant. True when it did. */
internal fun TransferStore.markDone(id: String, remoteId: String, mine: (UploadItem) -> Boolean): Boolean =
    updateUploadIf(id, mine = mine) {
        it.copy(state = TransferState.Done, doneBytes = it.totalBytes, remoteFileId = remoteId, partUrls = null, error = null)
    }

/**
 * After [cancelled] (and a grace period, see TransferManager.cancelUpload), removes the half-made
 * file it left on Frame.io once Frame.io says it is incomplete. When the file turns out complete
 * (every part went through first), it is kept and [complete] finishes the upload with it (its
 * argument marks it done; false when the upload was retried or cancelled again meanwhile). When
 * Frame.io can't tell, the file is left alone: a stray incomplete file is better than deleting a
 * finished one. [mayDelete] is asked right before the DELETE: false (e.g. signed out meanwhile)
 * leaves the file alone too.
 */
internal suspend fun discardCancelledUpload(
    api: FrameioApi,
    store: TransferStore,
    cancelled: CancelledUpload,
    mayDelete: () -> Boolean = { true },
    complete: suspend (markDone: () -> Boolean) -> Unit = { it() },
) {
    val remote = cancelled.remoteFileId ?: return
    if (!mayDelete()) return
    val found = runCatchingCancellable { api.discardIfIncomplete(cancelled.item.accountId, remote, mayDelete) }.getOrNull()
    if (found != RemoteUpload.Complete) return
    complete { store.markDone(cancelled.item.id, remote) { it.workId == cancelled.token } }
}
