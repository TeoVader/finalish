package dev.finalish.ui.viewer

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.core.net.toUri
import androidx.lifecycle.SavedStateHandle
import dev.finalish.R
import dev.finalish.core.data.AppSettings
import dev.finalish.core.data.CommentDraft
import dev.finalish.core.model.Comment
import dev.finalish.core.model.MediaKind
import dev.finalish.core.network.userMessage
import dev.finalish.core.notify.ActivityWatch
import dev.finalish.core.transfer.PartSource
import dev.finalish.core.transfer.TransferManager
import dev.finalish.core.transfer.TransferStore
import dev.finalish.core.util.Format
import java.io.IOException
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient

private const val DRAFT_KEY = "draft"

/** The viewer's comments: loading and live refresh, the composer, sending, editing and attachments. */
internal class ViewerComments(
    private val session: ViewerSession,
    saved: SavedStateHandle,
    private val settings: StateFlow<AppSettings>,
    private val transfers: TransferStore,
    private val transferManager: TransferManager,
    private val activityWatch: ActivityWatch,
    private val http: OkHttpClient,
) {
    private val state = session.state
    private val messages = session.messages
    private val scope = session.scope
    private val repo = session.repo
    private val player = session.player
    private val app = session.app
    private val account get() = session.account
    private var commentsJob: Job? = null

    // A new comment being written survives the app being killed in the background (not an edit).
    private val _composer = MutableStateFlow(ComposerState(text = saved.get<String>(DRAFT_KEY).orEmpty()))
    val composer: StateFlow<ComposerState> = _composer.asStateFlow()

    init {
        scope.launch {
            _composer.collect { c -> saved[DRAFT_KEY] = if (c.editing == null) c.text else "" }
        }
    }

    /** Polls comments so feedback from teammates appears live. Local optimistic comments are kept. */
    fun refresh() {
        val id = state.value.file?.id ?: return
        if (commentsJob?.isActive == true || _composer.value.sending || commentOps > 0) return
        load(id)
    }

    /** Comment changes still on their way to Frame.io (main thread only). */
    private var commentOps = 0
    private var reloadAfterOps = false

    /**
     * Runs a comment change. A refresh fetched before the change lands would put back what
     * it just changed (a deleted comment, an untick, a missing new one), so a load in flight
     * is dropped and done again once every change is in; none starts meanwhile.
     */
    private fun commentOp(block: suspend () -> Unit) {
        commentOps++
        if (commentsJob?.isActive == true) {
            commentsJob?.cancel()
            reloadAfterOps = true
        }
        scope.launch {
            try {
                block()
            } finally {
                commentOps--
                if (commentOps == 0 && reloadAfterOps) {
                    reloadAfterOps = false
                    state.value.file?.id?.let(::load)
                }
            }
        }
    }

    /** Loads [fileId]'s comments, keeping comments still on their way (queued offline or sending). */
    fun load(fileId: String) {
        commentsJob?.cancel()
        commentsJob = scope.launch {
            repo.comments(account, fileId).collect { r ->
                state.update { s ->
                    val pending = transfers.pendingComments.value.filter { it.fileId == fileId }.map { p ->
                        Comment(
                            id = p.localId, text = p.draft.text, fileId = fileId,
                            timestamp = p.draft.frame?.let { JsonPrimitive(it) }, duration = p.draft.durationFrames,
                            page = p.draft.page,
                            anchor = if (p.draft.anchorX != null && p.draft.anchorY != null) {
                                dev.finalish.core.model.Anchor(p.draft.anchorX, p.draft.anchorY)
                            } else null,
                            annotation = p.draft.annotation, owner = s.me, pending = true,
                            createdAt = Instant.ofEpochMilli(p.createdAt).toString(),
                        )
                    }
                    s.copy(
                        comments = sortComments(
                            (r.data.orEmpty() + pending + s.comments.filter { it.id.startsWith("local-") })
                                .distinctBy { it.id },
                        ),
                        commentsLoading = r.loading && r.data == null,
                    )
                }
                if (!r.loading && r.data != null) {
                    state.value.file?.takeIf { it.id == fileId }?.let { f ->
                        val all = r.data + r.data.flatMap { it.replies }
                        activityWatch.watchFile(
                            account, f.projectId, f.id, f.name,
                            all.mapNotNull { it.createdAt }.maxByOrNull { dev.finalish.core.notify.ActivityWatch.parse(it) },
                            commentCount = f.commentCount ?: all.size,
                            updatedAt = f.updatedAt,
                        )
                    }
                }
            }
        }
    }

    /**
     * Frame index for a comment at [ms]. Paused at the very end, the player reports
     * the full duration, which is one frame past the last one and the API rejects it.
     */
    private fun commentFrame(ms: Long, fps: Double): Int {
        val frame = Format.msToFrame(ms, fps)
        val dur = player.currentDurationMs.takeIf { it > 0 } ?: return frame
        val last = (Format.msToFrame(dur, fps) - 1).coerceAtLeast(0)
        return frame.coerceIn(0, last)
    }

    private fun sortComments(list: List<Comment>): List<Comment> =
        list.sortedWith(compareBy<Comment>({ session.commentMs(it) ?: Long.MAX_VALUE }, { it.createdAt }))

    // ---- Composer -------------------------------------------------------------

    /** A fresh composer, for a newly opened version. */
    fun resetComposer() { _composer.value = ComposerState() }

    fun setText(t: String) {
        // Typing into a still-focused field while the video plays starts a new comment too.
        if (_composer.value.text.isEmpty() && t.isNotEmpty()) onComposerFocus(true)
        _composer.update { it.copy(text = t) }
    }
    fun toggleAttachTime() = _composer.update { it.copy(attachTime = !it.attachTime, rangeStartMs = null) }
    fun toggleRange() = _composer.update {
        if (it.editing != null) {
            if (it.rangeStartMs != null) it.copy(rangeStartMs = null, rangeEdited = true)
            else {
                player.pause()
                val start = if (it.retime) player.currentPositionMs else (session.commentMs(it.editing) ?: player.currentPositionMs)
                it.copy(rangeStartMs = start, rangeEdited = true)
            }
        } else if (it.rangeStartMs != null) it.copy(rangeStartMs = null)
        else {
            player.pause()
            it.copy(rangeStartMs = player.currentPositionMs, attachTime = true)
        }
    }

    /**
     * Tapping the comment field: pause (default) or, if the user prefers to keep
     * watching, freeze the comment time at this moment.
     */
    fun onComposerFocus(focused: Boolean) {
        val c = _composer.value
        if (c.editing != null) return
        val kind = state.value.file?.kind
        if (kind != MediaKind.Video && kind != MediaKind.Audio) return
        if (focused) {
            if (!player.isPlaying || c.capturedMs != null) return
            if (settings.value.pauseOnComment) player.pause()
            else _composer.update { it.copy(capturedMs = player.currentPositionMs) }
        } else if (c.text.isBlank() && c.shapes.isEmpty() && c.anchor == null && c.attachments.isEmpty()) {
            // Abandoned draft: the next one takes a fresh time.
            _composer.update { it.copy(capturedMs = null) }
        }
    }

    /** Effective comment time: the captured moment, else the live playhead. */
    fun composerTimeMs(): Long = _composer.value.capturedMs ?: player.positionMs

    fun toggleDrawing() {
        player.pause()
        // Drawing pauses anyway; annotate the frame where the comment started.
        _composer.value.capturedMs?.let { player.seekTo(it); _composer.update { c -> c.copy(capturedMs = null) } }
        _composer.update { it.copy(drawing = !it.drawing, placingAnchor = false) }
        state.update { it.copy(selectedCommentId = null) }
    }

    fun setTool(t: DrawTool) = _composer.update { it.copy(tool = t) }
    fun setColor(c: Color) = _composer.update { it.copy(color = c) }
    fun addShape(s: Shape) = _composer.update { it.copy(shapes = it.shapes + s, redoShapes = emptyList()) }
    fun undoShape() = _composer.update {
        if (it.shapes.isEmpty()) it
        else it.copy(shapes = it.shapes.dropLast(1), redoShapes = it.redoShapes + it.shapes.last())
    }
    fun redoShape() = _composer.update {
        if (it.redoShapes.isEmpty()) it
        else it.copy(shapes = it.shapes + it.redoShapes.last(), redoShapes = it.redoShapes.dropLast(1))
    }
    fun clearShapes() = _composer.update { it.copy(shapes = emptyList(), redoShapes = emptyList()) }

    fun togglePlacingAnchor() {
        player.pause()
        _composer.value.capturedMs?.let { player.seekTo(it); _composer.update { c -> c.copy(capturedMs = null) } }
        _composer.update { it.copy(placingAnchor = !it.placingAnchor, drawing = false) }
    }

    fun placeAnchor(o: Offset) = _composer.update { it.copy(anchor = o, placingAnchor = false) }
    fun clearAnchor() = _composer.update { it.copy(anchor = null) }

    /** Editing loads the comment's drawing, pin and range so they can be changed too. */
    fun startEdit(c: Comment) {
        val startMs = session.commentMs(c)
        val hasRange = startMs != null && (c.duration ?: 0) > 0
        _composer.value = ComposerState(
            text = c.text,
            editing = c,
            attachTime = startMs != null,
            rangeStartMs = if (hasRange) startMs else null,
            rangeEdited = false,
            shapes = AnnotationCodec.decode(c.annotation),
            anchor = c.anchor?.let { Offset(it.x, it.y) },
        )
        if (startMs != null) {
            player.pause()
            val durMs = if (hasRange) ((c.duration ?: 0) * 1000.0 / session.fps()).toLong() else 0L
            player.seekTo(startMs + durMs)
        }
    }

    /** Moves the comment being edited to the current playhead. */
    fun retimeEditing() = _composer.update { it.copy(retime = true) }
    fun cancelEdit() { _composer.value = ComposerState() }

    fun requestComposerFocus(pause: Boolean = true) {
        if (pause) player.pause()
        _composer.update { it.copy(focusRequest = it.focusRequest + 1) }
    }

    fun send() {
        val c = _composer.value
        val file = state.value.file ?: return
        val text = c.text.trim()
        val hasEditContent = text.isNotEmpty() || c.shapes.isNotEmpty() || !c.editing?.attachments.isNullOrEmpty()
        val hasNewContent = text.isNotEmpty() || c.shapes.isNotEmpty() || c.attachments.isNotEmpty()
        if (c.sending || (c.editing != null && !hasEditContent) || (c.editing == null && !hasNewContent)) return

        c.editing?.let { editing ->
            _composer.update { it.copy(sending = true) }
            val fps = session.fps()
            val fields = buildMap<String, JsonElement> {
                if (text != editing.text) put("text", JsonPrimitive(text))
                val newAnnotation = AnnotationCodec.encode(c.shapes)
                if (newAnnotation != editing.annotation && !(newAnnotation == null && editing.annotation.isNullOrBlank())) {
                    put("annotation", newAnnotation?.let { JsonPrimitive(it) } ?: JsonNull)
                }
                val oldAnchor = editing.anchor?.let { Offset(it.x, it.y) }
                if (c.anchor != oldAnchor) {
                    put("anchor", c.anchor?.let { a -> buildJsonObject { put("x", a.x); put("y", a.y) } } ?: JsonNull)
                }
                if (c.retime) {
                    put("timestamp", JsonPrimitive(commentFrame(player.currentPositionMs, fps)))
                }
                if (c.rangeEdited) {
                    val rangeStart = c.rangeStartMs
                    if (rangeStart == null) {
                        put("duration", JsonNull)
                    } else {
                        val pos = player.currentPositionMs
                        val start = minOf(rangeStart, pos)
                        val end = maxOf(rangeStart, pos)
                        val startFrame = commentFrame(start, fps)
                        val durFrames = (commentFrame(end, fps) - startFrame).coerceAtLeast(0)
                        if (durFrames > 0) {
                            put("timestamp", JsonPrimitive(startFrame))
                            put("duration", JsonPrimitive(durFrames))
                        } else {
                            put("duration", JsonNull)
                        }
                    }
                }
            }
            commentOp {
                if (fields.isEmpty()) { _composer.value = ComposerState(); return@commentOp }
                runCatching { repo.updateCommentFields(account, editing.id, fields) }
                    .onSuccess { updated ->
                        replaceComment(editing.id) {
                            it.copy(
                                text = updated.text, textEditedAt = updated.textEditedAt,
                                annotation = updated.annotation, anchor = updated.anchor,
                                timestamp = updated.timestamp ?: it.timestamp,
                                duration = if ("duration" in fields) updated.duration else it.duration,
                            )
                        }
                    }
                    .onFailure { messages.emit(it.userMessage()) }
                _composer.value = ComposerState()
                persistComments()
            }
            return
        }

        val timed = file.kind == MediaKind.Video || file.kind == MediaKind.Audio
        val fps = session.fps()
        val pos = c.capturedMs ?: player.currentPositionMs
        val start = c.rangeStartMs?.let { minOf(it, pos) } ?: pos
        val end = c.rangeStartMs?.let { maxOf(it, pos) }
        val frame = if (timed && c.attachTime) commentFrame(start, fps) else null
        val draft = CommentDraft(
            text = text,
            frame = frame,
            durationFrames = end?.let { commentFrame(it, fps) - (frame ?: 0) }?.takeIf { frame != null && it > 0 },
            page = if (file.kind == MediaKind.Pdf) state.value.pdfPage else null,
            anchorX = c.anchor?.x,
            anchorY = c.anchor?.y,
            annotation = AnnotationCodec.encode(c.shapes),
        )

        val tempId = "local-" + UUID.randomUUID()
        val optimistic = Comment(
            id = tempId, text = text, fileId = file.id, timestamp = frame?.let { JsonPrimitive(it) },
            duration = draft.durationFrames, annotation = draft.annotation, owner = state.value.me,
            anchor = c.anchor?.let { dev.finalish.core.model.Anchor(it.x, it.y) },
            createdAt = Instant.now().toString(), pending = true, page = draft.page,
        )
        state.update { it.copy(comments = sortComments(it.comments + optimistic), selectedCommentId = tempId) }
        val attachments = c.attachments
        _composer.value = ComposerState(attachTime = c.attachTime)

        submitComment(tempId, file.id, draft, attachments)
    }

    /** Comments Frame.io refused, by temporary id, so "Retry" can resend them as they were. */
    private val failedDrafts = mutableMapOf<String, Pair<CommentDraft, List<PendingAttachment>>>()

    /** Temporary ids of comments on their way to Frame.io right now (main thread only). */
    private val inFlight = mutableSetOf<String>()

    /**
     * Comments deleted while they were still sending, by temporary id. The send can't be
     * called back, so its outcome is undone when it arrives: a created comment is deleted
     * again and a failed one is dropped instead of being queued or offered for retry.
     */
    private val cancelledSends = mutableSetOf<String>()

    private fun submitComment(tempId: String, fileId: String, draft: CommentDraft, attachments: List<PendingAttachment>) {
        inFlight += tempId
        commentOp {
            val result = runCatching { repo.createComment(account, fileId, draft) }
            inFlight -= tempId
            if (cancelledSends.remove(tempId)) {
                failedDrafts.remove(tempId)
                result.getOrNull()?.let { created -> undoCancelledSend(created.id) }
                return@commentOp
            }
            result
                .onSuccess { created ->
                    failedDrafts.remove(tempId)
                    if (state.value.file?.id == fileId) {
                        replaceComment(tempId) { created.copy(owner = created.owner ?: state.value.me) }
                        state.update { s -> if (s.file?.id == fileId) s.copy(selectedCommentId = created.id) else s }
                    }
                    if (attachments.isNotEmpty()) uploadAttachments(created.id, attachments)
                }
                .onFailure { err ->
                    // The offline queue keeps only the text: a comment with attachments stays here
                    // with Retry instead, so its files aren't silently dropped.
                    if (err is IOException && attachments.isEmpty()) {
                        failedDrafts.remove(tempId)
                        val queued = transferManager.queueOfflineComment(account, fileId, draft)
                        // Becomes the queued comment, so it isn't shown twice and leaves once it's sent.
                        if (state.value.file?.id == fileId) {
                            replaceComment(tempId) { it.copy(id = queued.localId) }
                            state.update { s -> if (s.file?.id == fileId && s.selectedCommentId == tempId) s.copy(selectedCommentId = queued.localId) else s }
                        }
                        messages.emit(session.str(R.string.viewer_msg_offline_comment_queued))
                    } else {
                        failedDrafts[tempId] = draft to attachments
                        if (state.value.file?.id == fileId) {
                            replaceComment(tempId) { it.copy(pending = false, failed = true) }
                        }
                        messages.emit(
                            if (err is IOException) session.str(R.string.viewer_msg_offline_comment_retry)
                            else err.userMessage(),
                        )
                    }
                }
            if (state.value.file?.id == fileId) persistComments()
        }
    }

    /** Deletes a comment that was removed from the list while it was being created. */
    private suspend fun undoCancelledSend(commentId: String) {
        runCatching { repo.deleteComment(account, commentId) }
            .onFailure {
                // It stays on Frame.io: the next load shows it again so it can be deleted by hand.
                reloadAfterOps = true
                messages.emit(it.userMessage())
            }
    }

    fun retryComment(c: Comment) {
        val (draft, attachments) = failedDrafts[c.id] ?: return
        replaceComment(c.id) { it.copy(pending = true, failed = false) }
        submitComment(c.id, c.fileId.ifBlank { state.value.file?.id ?: return }, draft, attachments)
    }

    fun addAttachments(uris: List<android.net.Uri>) {
        val resolver = app.contentResolver
        val picked = uris.take(6).map { uri ->
            var name = uri.lastPathSegment ?: "attachment"
            var size = 0L
            resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)
                ?.use { cur -> if (cur.moveToFirst()) { cur.getString(0)?.let { name = it }; if (!cur.isNull(1)) size = cur.getLong(1) } }
            PendingAttachment(uri.toString(), name, size, resolver.getType(uri) ?: "application/octet-stream")
        }
        _composer.update { it.copy(attachments = (it.attachments + picked).take(6)) }
    }

    fun removeAttachment(a: PendingAttachment) = _composer.update { it.copy(attachments = it.attachments - a) }

    /** Creates attachment records then streams the bytes to the presigned URLs. */
    private fun uploadAttachments(commentId: String, list: List<PendingAttachment>) {
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val resolver = app.contentResolver
            var ok = 0
            for (a in list) {
                runCatching {
                    // Some providers leave SIZE out: ask the file itself. Unknown would create an empty attachment.
                    val size = a.size.takeIf { it > 0 } ?: statSize(a.uri)
                    if (size <= 0) error(session.str(R.string.viewer_msg_attach_no_size))
                    val created = repo.createAttachment(account, commentId, a.name, size, a.mediaType)
                    val urls = created.uploadUrls.orEmpty()
                    if (urls.isEmpty()) error(session.str(R.string.core_error_generic))
                    val part = (size + urls.size - 1) / urls.size
                    PartSource(resolver, a.uri.toUri()).use { source ->
                        urls.forEachIndexed { i, url ->
                            val start = i * part
                            val len = minOf(part, size - start)
                            val req = okhttp3.Request.Builder().url(url)
                                .put(partBody(source, start, len))
                                .header("x-amz-acl", "private")
                                .header("Content-Type", a.mediaType)
                                .build()
                            http.newCall(req).execute().use { if (!it.isSuccessful) error(session.str(R.string.viewer_msg_upload_failed, it.code)) }
                        }
                    }
                    ok++
                }.onFailure { messages.emit(session.str(R.string.viewer_msg_attach_failed, a.name, it.userMessage())) }
            }
            if (ok > 0) {
                messages.emit(app.resources.getQuantityString(R.plurals.viewer_msg_attachments_uploaded, ok, ok))
                refresh()
            }
        }
    }

    private fun statSize(uri: String): Long = runCatching {
        app.contentResolver.openFileDescriptor(uri.toUri(), "r")?.use { it.statSize } ?: -1L
    }.getOrDefault(-1L)

    /** Sends exactly [len] bytes from [start] without holding the part in memory; a short file fails the part. */
    private fun partBody(source: PartSource, start: Long, len: Long) = object : okhttp3.RequestBody() {
        override fun contentType(): okhttp3.MediaType? = null
        override fun contentLength() = len
        override fun writeTo(sink: okio.BufferedSink) {
            source.read(start) { stream ->
                val buf = ByteArray(128 * 1024)
                var remaining = len
                while (remaining > 0) {
                    val n = stream.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    // The file got shorter since it was picked: don't pad the part.
                    if (n < 0) throw java.io.FileNotFoundException("Attachment ended early")
                    sink.write(buf, 0, n)
                    remaining -= n
                }
            }
        }
    }

    fun deleteAttachment(c: Comment, attachmentId: String) {
        replaceComment(c.id) { it.copy(attachments = it.attachments?.filterNot { a -> a.id == attachmentId }) }
        scope.launch {
            runCatching { repo.deleteAttachment(account, c.id, attachmentId) }.onFailure { messages.emit(it.userMessage()); refresh() }
        }
    }

    fun toggleComplete(c: Comment) {
        val done = !c.isCompleted
        replaceComment(c.id) { it.copy(completedAt = if (done) Instant.now().toString() else null) }
        commentOp {
            runCatching { repo.updateComment(account, c.id, completed = done) }
                .onFailure {
                    replaceComment(c.id) { it.copy(completedAt = c.completedAt) }
                    messages.emit(it.userMessage())
                }
            persistComments()
        }
    }

    fun deleteComment(c: Comment) {
        state.update { s -> s.copy(comments = s.comments.filterNot { it.id == c.id }) }
        if (c.failed) {
            failedDrafts.remove(c.id)
            return
        }
        if (c.pending) {
            // Still sending: undone once the send's outcome arrives. Otherwise it's in the offline queue.
            if (c.id in inFlight) cancelledSends += c.id else transfers.removePending(c.id)
            return
        }
        commentOp {
            runCatching { repo.deleteComment(account, c.id) }
                .onSuccess { messages.emit(session.str(R.string.viewer_msg_comment_deleted)) }
                .onFailure {
                    state.update { s -> s.copy(comments = sortComments(s.comments + c)) }
                    messages.emit(it.userMessage())
                }
            persistComments()
        }
    }

    private fun replaceComment(id: String, block: (Comment) -> Comment) =
        state.update { s -> s.copy(comments = sortComments(s.comments.map { if (it.id == id) block(it) else it })) }

    private suspend fun persistComments() {
        val f = state.value.file ?: return
        repo.storeComments(account, f.id, state.value.comments.filterNot { it.pending || it.failed })
    }
}
