package dev.finalish.core.transfer

import dev.finalish.core.network.FrameioApi
import dev.finalish.core.util.runCatchingCancellable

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
 * error, rate limit): the caller must then leave the file alone, as it may be complete.
 */
internal suspend fun FrameioApi.remoteUpload(account: String, fileId: String): RemoteUpload =
    try {
        if (fileStatus(account, fileId).data.uploadComplete) RemoteUpload.Complete else RemoteUpload.Incomplete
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
 * After the user cancelled upload [id], removes the half-made file [remote] it left on Frame.io.
 * When the file turns out complete (every part went through first), it is kept and the upload
 * shows as done instead, unless it was retried meanwhile. When Frame.io can't be asked, the file
 * is left alone: a stray incomplete file is better than deleting a finished one.
 */
internal suspend fun discardCancelledUpload(api: FrameioApi, store: TransferStore, id: String, account: String, remote: String) {
    val found = runCatchingCancellable { api.discardIfIncomplete(account, remote) }.getOrNull()
    if (found != RemoteUpload.Complete) return
    store.updateUpload(id) {
        if (it.state == TransferState.Cancelled && it.remoteFileId == null) {
            it.copy(state = TransferState.Done, remoteFileId = remote, doneBytes = it.totalBytes, error = null)
        } else {
            it
        }
    }
}
