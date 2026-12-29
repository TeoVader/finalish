package dev.finalish.ui.viewer

import androidx.core.graphics.scale
import androidx.core.net.toUri
import dev.finalish.R
import dev.finalish.core.model.Asset
import dev.finalish.core.network.userMessage
import dev.finalish.core.transfer.TransferManager
import dev.finalish.core.util.Format
import dev.finalish.ui.report
import java.io.File
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The still's file name: the file's name without its extension, made safe for a local path (a
 * server name may hold `/` or `..`), then the timecode.
 */
internal fun stillFileName(fileName: String, timecode: String): String =
    "${Format.safeFileName(fileName.substringBeforeLast('.'), "frame")}_${Format.safeFileName(timecode, "frame")}.png"

/** The viewer's file actions: stills, shares, copy and move, rename, delete, downloads and new versions. */
internal class ViewerFileActions(private val session: ViewerSession, private val transferManager: TransferManager) {
    private val state = session.state
    private val messages = session.messages
    private val scope = session.scope
    private val repo = session.repo
    private val player = session.player
    private val app = session.app
    private val account get() = session.account

    /**
     * Saves the current frame as a PNG in Pictures/Finalish.
     * Pauses playback immediately before the network check so the frame cannot advance, tries to
     * extract a higher-resolution frame via [android.media.MediaMetadataRetriever] when playing a
     * lower rendition, optionally burns in visible annotations, and reports the saved resolution.
     */
    fun downloadStill(
        includeAnnotations: Boolean = false,
        shapes: List<Shape> = emptyList(),
        anchors: List<androidx.compose.ui.geometry.Offset> = emptyList(),
    ) {
        val f = state.value.file ?: return
        // Freeze the playhead BEFORE the network call so the saved frame never drifts.
        player.pause()
        val capturedPosMs = player.currentPositionMs
        val fallbackBitmap = player.captureFrame()
        val currentUri = player.loadedUri
        val par = player.videoPixelAspectRatio
        val fps = session.fps()
        val sourceTc = session.sourceTimecode()
        scope.launch {
            var retrieved: android.graphics.Bitmap? = null
            var finalBitmap: android.graphics.Bitmap? = null
            try {
                runCatching {
                    val (fresh, _) = requireDownload(f.id)
                    if (state.value.file?.id != f.id) return@launch
                    val highResUrl = pickHigherResStillUrl(fresh, currentUri)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        retrieved = highResUrl?.let { extractFrameAtMs(it, capturedPosMs, par) }
                        val best = when {
                            retrieved != null && fallbackBitmap != null ->
                                if (retrieved!!.width.toLong() * retrieved!!.height >= fallbackBitmap.width.toLong() * fallbackBitmap.height) retrieved!! else fallbackBitmap
                            retrieved != null -> retrieved!!
                            else -> fallbackBitmap
                        } ?: error(session.str(R.string.viewer_msg_no_frame))
                        finalBitmap = if (includeAnnotations && (shapes.isNotEmpty() || anchors.isNotEmpty())) {
                            burnAnnotationsOntoBitmap(best, shapes, anchors)
                        } else best
                        val tc = Format.timecode(capturedPosMs, fps, sourceTc.startFrame, sourceTc.dropFrame)
                            .replace(':', '-')
                            .replace(';', '-')
                        val name = stillFileName(f.name, tc)
                        runCatching { saveImage(finalBitmap!!, name) }.getOrElse { error(session.str(R.string.viewer_msg_still_failed)) }
                        finalBitmap!!.width to finalBitmap!!.height
                    }
                }.onSuccess { (w, h) -> messages.emit(session.str(R.string.viewer_msg_still_saved, w, h)) }
                    .onFailure { messages.emit(it.message ?: it.userMessage()) }
            } finally {
                val distinct = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<android.graphics.Bitmap, Boolean>())
                fallbackBitmap?.let { distinct += it }
                retrieved?.let { distinct += it }
                finalBitmap?.let { distinct += it }
                distinct.forEach { bmp -> if (!bmp.isRecycled) bmp.recycle() }
            }
        }
    }

    private fun extractFrameAtMs(url: String, positionMs: Long, par: Float): android.graphics.Bitmap? {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(url, emptyMap())
            val raw = retriever.getFrameAtTime(positionMs * 1000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST) ?: return null
            val target = displayFrameSize(raw.width, raw.height, par, rotationDegrees = 0)
            if (target != null && (target.first != raw.width || target.second != raw.height)) {
                val scaled = raw.scale(target.first, target.second)
                if (scaled !== raw && !raw.isRecycled) raw.recycle()
                scaled
            } else raw
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Export always needs a fresh online grant and role download access, even when an offline copy exists. */
    private suspend fun requireDownload(fileId: String): Pair<Asset, String> {
        if (!state.value.access.download) error(session.str(R.string.viewer_msg_downloads_disabled))
        val fresh = repo.fileNow(account, fileId)
        val url = fresh.mediaLinks?.original?.downloadUrl
            ?: error(session.str(R.string.viewer_msg_downloads_disabled))
        return fresh to url
    }

    private fun saveImage(bitmap: android.graphics.Bitmap, name: String) {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Finalish")
            }
            val uri = app.contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("insert failed")
            app.contentResolver.openOutputStream(uri)!!.use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        } else {
            val dir = File(app.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES), "Finalish").apply { mkdirs() }
            File(dir, name).outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private val _projectShares = MutableStateFlow<List<dev.finalish.core.model.Share>?>(null)
    val projectShares = _projectShares.asStateFlow()

    private var projectSharesJob: kotlinx.coroutines.Job? = null

    /** Called each time the action sheet opens: one collector at a time, the previous one cancelled. */
    fun loadProjectShares() {
        val f = state.value.file ?: return
        projectSharesJob?.cancel()
        projectSharesJob = scope.launch {
            repo.shares(account, f.projectId).collect { r ->
                if (r.data != null) _projectShares.value = r.data else if (!r.loading) _projectShares.value = emptyList()
            }
        }
    }

    fun addToShare(share: dev.finalish.core.model.Share, singleVersion: Boolean = false) {
        val a = (if (singleVersion) state.value.file else session.browsedAsset()) ?: return
        scope.launch {
            messages.report({ session.str(R.string.viewer_msg_added_to_share, share.name ?: session.str(R.string.viewer_msg_share_fallback)) }) {
                repo.addToShare(account, share.id, a.id)
            }
        }
    }

    /** Project root + parent folder, for "View in project" and "Move to…". */
    suspend fun projectLocation(): Triple<String, String, String>? = runCatching {
        val f = state.value.file ?: return null
        val project = repo.project(account, f.projectId)
        val parentId = (if (session.boundType == "version_stack") null else f.parentId)
            ?: runCatching { repo.versionStackParent(account, session.boundId) }.getOrNull()
            ?: project.rootFolderId
        val name = if (parentId == project.rootFolderId) project.name
        else runCatching { repo.folder(account, parentId).name }.getOrDefault(project.name)
        Triple(project.rootFolderId, parentId, name)
    }.getOrNull()

    suspend fun projectRoot(): String? = runCatching {
        repo.project(account, state.value.file?.projectId ?: return null).rootFolderId
    }.getOrNull()

    private suspend fun invalidateParentFolder(asset: Asset) {
        val parent = if (asset.type == "version_stack") {
            dev.finalish.core.util.runCatchingCancellable { repo.versionStackParent(account, asset.id) }.getOrNull()
        } else {
            asset.parentId
        }
        parent?.let { repo.invalidateFolder(account, it) }
    }

    fun copyTo(folderId: String, folderName: String) {
        val a = session.browsedAsset() ?: return
        scope.launch {
            messages.report({ session.str(R.string.viewer_msg_copied_to, folderName) }) {
                repo.copy(account, a, folderId)
                repo.invalidateFolder(account, folderId)
            }
        }
    }

    /** "Duplicate": a copy next to the original (a stack's copy goes beside the stack). */
    fun duplicate() {
        val a = session.browsedAsset() ?: return
        scope.launch {
            messages.report({ session.str(R.string.viewer_msg_duplicated, a.name) }) {
                val parent = if (a.type == "version_stack") repo.versionStackParent(account, a.id) else a.parentId
                val dest = parent ?: error(session.str(R.string.viewer_msg_no_folder_to_copy))
                repo.copy(account, a, dest)
                repo.invalidateFolder(account, dest)
            }
        }
    }

    fun rename(name: String) {
        val a = session.browsedAsset() ?: return
        val clean = name.trim().takeIf { it.isNotEmpty() && it != a.name } ?: return
        scope.launch {
            messages.report({ session.str(R.string.viewer_msg_renamed) }) {
                repo.rename(account, a, clean)
                invalidateParentFolder(a)
            }
                .onSuccess {
                    state.update { s ->
                        if (a.type == "version_stack") s.copy(stackName = clean)
                        else s.copy(file = s.file?.copy(name = clean))
                    }
                }
        }
    }

    private val _closed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Fires when the file is gone (deleted here): the viewer closes. */
    val closed = _closed.asSharedFlow()

    fun delete() {
        val a = session.browsedAsset() ?: return
        scope.launch {
            messages.report {
                repo.delete(account, a)
                invalidateParentFolder(a)
            }.onSuccess { _closed.emit(Unit) }
        }
    }

    /** "Unstack": every version becomes a separate file in the folder; the stack is gone, so the viewer closes. */
    fun unstack() {
        if (session.boundType != "version_stack") return
        scope.launch {
            messages.report({ n: Int -> session.plural(R.plurals.viewer_msg_unstacked, n) }) { repo.unstack(account, session.boundId) }
                .onSuccess { _closed.emit(Unit) }
        }
    }

    fun moveTo(folderId: String, folderName: String) {
        val a = session.browsedAsset() ?: return
        scope.launch {
            messages.report({ session.str(R.string.viewer_msg_moved_to, folderName) }) {
                val previousParent = if (a.type == "version_stack") {
                    dev.finalish.core.util.runCatchingCancellable { repo.versionStackParent(account, a.id) }.getOrNull()
                } else {
                    a.parentId
                }
                repo.move(account, a, folderId)
                previousParent?.let { repo.invalidateFolder(account, it) }
                repo.invalidateFolder(account, folderId)
            }
        }
    }

    /** Saves the original file to Downloads/Finalish via the system download manager. */
    fun saveToDevice() {
        val f = state.value.file ?: return
        scope.launch {
            runCatching {
                val (fresh, _) = requireDownload(f.id)
                dev.finalish.core.transfer.saveToDevice(app, repo, account, f, prefetched = fresh)
            }.onSuccess { messages.emit(session.str(R.string.viewer_msg_downloading, f.name)) }
                .onFailure { messages.emit(it.message ?: it.userMessage()) }
        }
    }

    /** Hands the file to another app: the offline copy if there is one, else the original's link. */
    fun openWith(activityContext: android.content.Context) {
        val snapshot = state.value
        val f = snapshot.file ?: return
        val type = f.media.mediaType ?: "*/*"
        // The link may need a network call: don't keep the Activity alive across it.
        val context = activityContext.applicationContext
        scope.launch {
            runCatching {
                val (_, downloadUrl) = requireDownload(f.id)
                val uri = snapshot.offlinePath?.let { File(it) }?.takeIf { it.exists() }?.let {
                    androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".files", it)
                } ?: downloadUrl.toUri()
                val view = android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(uri, type)
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                context.startActivity(
                    android.content.Intent.createChooser(view, session.str(R.string.viewer_open_file_with, f.name))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure { messages.emit(it.message ?: it.userMessage()) }
        }
    }

    fun downloadForOffline() {
        val f = state.value.file ?: return
        scope.launch {
            runCatching {
                val (fresh, _) = requireDownload(f.id)
                transferManager.download(account, fresh)
            }.onSuccess { messages.emit(session.str(R.string.viewer_msg_saving_offline, f.name)) }
                .onFailure { messages.emit(it.message ?: it.userMessage()) }
        }
    }

    /** "+ New version": upload [uri] next to this file and stack it on top (of the stack, or of this file). */
    fun uploadNewVersion(uri: android.net.Uri) {
        val f = state.value.file ?: return
        scope.launch {
            val (_, folderId, folderName) = projectLocation() ?: return@launch messages.emit(session.str(R.string.viewer_msg_folder_not_found))
            val target = if (session.boundType == "version_stack") Asset(id = session.boundId, type = "version_stack", name = f.name) else f
            transferManager.upload(account, folderId, folderName, listOf(uri), stackOnto = target)
            messages.emit(session.str(R.string.viewer_msg_uploading_version))
        }
    }

    fun removeOffline() {
        val f = state.value.file ?: return
        transferManager.cancelDownload(f.id)
        state.update { it.copy(offlinePath = null) }
    }
}

/**
 * Picks a higher-resolution rendition URL to extract a still frame from when the currently playing
 * stream is lower than `highQuality` (or a hardware-decodable `original`). Compares by stable
 * [PlayerController.cacheKey] so rotated Frame.io signatures don't trigger redundant fetches.
 */
internal fun pickHigherResStillUrl(
    file: Asset,
    currentUri: String?,
    originalPlayable: Boolean = isOriginalVideoHardwarePlayable(file),
): String? {
    val currentKey = currentUri?.takeIf { it.isNotBlank() }?.let { PlayerController.cacheKey(it.toUri()) }
    fun sameAsCurrent(url: String): Boolean =
        currentKey != null && PlayerController.cacheKey(url.toUri()) == currentKey
    val orig = file.urlOf(RenditionSource.Original)?.takeIf { originalPlayable }
    val hq = file.urlOf(RenditionSource.HighQuality)
    return when {
        orig != null && !sameAsCurrent(orig) -> orig
        hq != null && !sameAsCurrent(hq) && (orig == null || !sameAsCurrent(orig)) -> hq
        else -> null
    }
}

/** Draws normalized frame [shapes] and [anchors] onto a mutable copy of [source] for annotated still export. */
internal fun burnAnnotationsOntoBitmap(
    source: android.graphics.Bitmap,
    shapes: List<Shape>,
    anchors: List<androidx.compose.ui.geometry.Offset>,
): android.graphics.Bitmap {
    val out = source.copy(android.graphics.Bitmap.Config.ARGB_8888, true)
        ?: error("Could not allocate mutable bitmap for annotations")
    val canvas = android.graphics.Canvas(out)
    val w = out.width.toFloat()
    val h = out.height.toFloat()
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = android.graphics.Paint.Cap.ROUND
        strokeJoin = android.graphics.Paint.Join.ROUND
    }
    val path = android.graphics.Path()
    val minDim = minOf(w, h)
    for (s in shapes) {
        if (s.points.isEmpty()) continue
        val sw = (s.size / 1000f * minDim).coerceIn(2f, (minDim * 0.025f).coerceAtLeast(18f))
        paint.color = android.graphics.Color.argb(
            (s.color.alpha * 255).toInt(),
            (s.color.red * 255).toInt(),
            (s.color.green * 255).toInt(),
            (s.color.blue * 255).toInt(),
        )
        paint.strokeWidth = sw
        when (s.tool) {
            DrawTool.Pen -> {
                if (s.points.size == 1) {
                    paint.style = android.graphics.Paint.Style.FILL
                    canvas.drawCircle(s.points[0].x * w, s.points[0].y * h, sw / 2f, paint)
                } else {
                    paint.style = android.graphics.Paint.Style.STROKE
                    path.rewind()
                    var prevX = s.points[0].x * w
                    var prevY = s.points[0].y * h
                    path.moveTo(prevX, prevY)
                    for (i in 1 until s.points.size) {
                        val curX = s.points[i].x * w
                        val curY = s.points[i].y * h
                        path.quadTo(prevX, prevY, (prevX + curX) * 0.5f, (prevY + curY) * 0.5f)
                        prevX = curX
                        prevY = curY
                    }
                    path.lineTo(prevX, prevY)
                    canvas.drawPath(path, paint)
                }
            }
            DrawTool.Line -> {
                paint.style = android.graphics.Paint.Style.STROKE
                val a = s.points.first()
                val b = s.points.last()
                canvas.drawLine(a.x * w, a.y * h, b.x * w, b.y * h, paint)
            }
            DrawTool.Arrow -> {
                paint.style = android.graphics.Paint.Style.STROKE
                val a = s.points.first()
                val b = s.points.last()
                val ax = a.x * w; val ay = a.y * h
                val bx = b.x * w; val by = b.y * h
                canvas.drawLine(ax, ay, bx, by, paint)
                val angle = kotlin.math.atan2(by - ay, bx - ax)
                val head = sw * 4.2f
                val spread = 0.5f
                canvas.drawLine(bx, by, bx - head * kotlin.math.cos(angle - spread), by - head * kotlin.math.sin(angle - spread), paint)
                canvas.drawLine(bx, by, bx - head * kotlin.math.cos(angle + spread), by - head * kotlin.math.sin(angle + spread), paint)
            }
            DrawTool.Rect -> {
                paint.style = android.graphics.Paint.Style.STROKE
                val a = s.points.first()
                val b = s.points.last()
                val rect = android.graphics.RectF(
                    minOf(a.x, b.x) * w, minOf(a.y, b.y) * h,
                    maxOf(a.x, b.x) * w, maxOf(a.y, b.y) * h,
                )
                canvas.drawRoundRect(rect, sw * 1.2f, sw * 1.2f, paint)
            }
            DrawTool.Ellipse -> {
                paint.style = android.graphics.Paint.Style.STROKE
                val a = s.points.first()
                val b = s.points.last()
                val rect = android.graphics.RectF(
                    minOf(a.x, b.x) * w, minOf(a.y, b.y) * h,
                    maxOf(a.x, b.x) * w, maxOf(a.y, b.y) * h,
                )
                canvas.drawOval(rect, paint)
            }
        }
    }
    if (anchors.isNotEmpty()) {
        val rOuter = (w * 0.014f).coerceIn(8f, 28f)
        val rInner = rOuter * 0.72f
        paint.style = android.graphics.Paint.Style.FILL
        for (pin in anchors) {
            val cx = pin.x * w
            val cy = pin.y * h
            paint.color = android.graphics.Color.WHITE
            canvas.drawCircle(cx, cy, rOuter, paint)
            paint.color = android.graphics.Color.rgb(0x9B, 0x6B, 0xFF)
            canvas.drawCircle(cx, cy, rInner, paint)
        }
    }
    return out
}
