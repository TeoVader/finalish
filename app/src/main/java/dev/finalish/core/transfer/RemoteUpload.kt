package dev.finalish.core.transfer

import dev.finalish.core.network.FrameioApi
import dev.finalish.core.util.runCatchingCancellable
import java.io.IOException
import java.util.UUID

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
 * with any comments made on it since. Returns what was found; throws like [remoteUpload] when
 * that is unknown, and then nothing is deleted.
 */
internal suspend fun FrameioApi.discardIfIncomplete(account: String, fileId: String): RemoteUpload {
    val found = remoteUpload(account, fileId)
    if (found == RemoteUpload.Incomplete) runCatchingCancellable { delete(account, "files", fileId) }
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

/** Parts sent at the same time by [UploadWorker]: at most this many can still land after a cancel. */
internal const val MAX_PARTS_IN_FLIGHT = 3

/** Start of the [UploadItem.workId] a cancel leaves: no run owns the upload any more. */
internal const val CANCELLED_WORK = "cancelled:"

/** What [markCancelled] stopped. */
internal data class CancelledUpload(
    /** The upload as it was just before. */
    val item: UploadItem,
    /** The [UploadItem.workId] the cancel left: the upload is untouched since while it still has it. */
    val token: String,
    /** The half-made file the upload left on Frame.io, if any (a local upload only). */
    val remoteFileId: String?,
    /**
     * So few parts were missing that the ones still in flight may complete the file after all,
     * and Frame.io may take a moment to say so.
     */
    val mayComplete: Boolean,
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
    val missing = item.partUrls?.indices?.count { it !in item.doneParts } ?: 0
    return CancelledUpload(
        item = item,
        token = token,
        remoteFileId = item.remoteFileId?.takeIf { item.remoteSource == null },
        mayComplete = missing <= MAX_PARTS_IN_FLIGHT,
    )
}

/** Shows upload [id] as done as [remoteId], only when [mine] holds for it at that instant. True when it did. */
internal fun TransferStore.markDone(id: String, remoteId: String, mine: (UploadItem) -> Boolean): Boolean =
    updateUploadIf(id, mine = mine) {
        it.copy(state = TransferState.Done, doneBytes = it.totalBytes, remoteFileId = remoteId, partUrls = null, error = null)
    }

/**
 * After [cancelled], removes the half-made file it left on Frame.io once Frame.io says it is
 * incomplete. When the file turns out complete (every part went through first), it is kept and
 * [complete] finishes the upload with it (its argument marks it done; false when the upload was
 * retried or cancelled again meanwhile). When Frame.io can't tell, the file is left alone: a
 * stray incomplete file is better than deleting a finished one.
 */
internal suspend fun discardCancelledUpload(
    api: FrameioApi,
    store: TransferStore,
    cancelled: CancelledUpload,
    complete: suspend (markDone: () -> Boolean) -> Unit = { it() },
) {
    val remote = cancelled.remoteFileId ?: return
    val found = runCatchingCancellable { api.discardIfIncomplete(cancelled.item.accountId, remote) }.getOrNull()
    if (found != RemoteUpload.Complete) return
    complete { store.markDone(cancelled.item.id, remote) { it.workId == cancelled.token } }
}
