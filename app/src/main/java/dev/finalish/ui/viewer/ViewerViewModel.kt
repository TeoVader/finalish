package dev.finalish.ui.viewer

import android.app.Application
import android.net.ConnectivityManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.finalish.R
import dev.finalish.core.data.AppSettings
import dev.finalish.core.data.FrameioRepository
import dev.finalish.core.data.PlaybackQuality
import dev.finalish.core.data.SettingsStore
import dev.finalish.core.model.Asset
import dev.finalish.core.model.Comment
import dev.finalish.core.model.MediaKind
import dev.finalish.core.model.MetadataField
import dev.finalish.core.model.SelectOption
import dev.finalish.core.model.Share
import dev.finalish.core.model.User
import dev.finalish.core.notify.ActivityWatch
import dev.finalish.core.transfer.TransferManager
import dev.finalish.core.transfer.TransferState
import dev.finalish.core.transfer.TransferStore
import dev.finalish.core.transfer.isTransient
import dev.finalish.ui.application
import dev.finalish.ui.container
import dev.finalish.ui.report
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * One opened file: playback, versions and the side panel's state. Comments and the composer,
 * metadata edits and file actions live in [ViewerComments], [ViewerMetadata] and
 * [ViewerFileActions]; this class hands their calls through so screens see one ViewModel.
 */
class ViewerViewModel(
    app: Application,
    private val saved: androidx.lifecycle.SavedStateHandle,
    private val repo: FrameioRepository,
    private val settingsStore: SettingsStore,
    private val transfers: TransferStore,
    private val transferManager: TransferManager,
    private val activityWatch: ActivityWatch,
    private val http: OkHttpClient,
    newPlayer: () -> PlayerController,
) : AndroidViewModel(app) {
    /** Renditions of this file that don't play here; its links change, the renditions don't. */
    private val failedSources = mutableSetOf<RenditionSource>()
    /** The rendition in the player; null for an offline copy. */
    private var loadedSource: RenditionSource? = null
    private val recovery = PlaybackRecovery()
    private var recoveryJob: Job? = null
    /** Playback stopped for lack of a connection: to pick up as soon as there is one. */
    private var waitingForNetwork = false

    val player: PlayerController = newPlayer().also { p ->
        p.onError = { failed, e -> onPlaybackError(failed, e.errorCode, e.httpStatus()) }
        p.onReady = {
            recovery.onReady()
            waitingForNetwork = false
            ensureScrubPrepared()
        }
        // Play pressed on an error: try again now, with all the attempts.
        p.onRetry = {
            recovery.reset()
            refreshAndResume(0)
        }
        p.onNoPicture = {
            // Only an original can hold a codec we couldn't tell; the proxies are always H.264.
            val original = session.state.value.file?.takeIf { it.kind == MediaKind.Video }?.urlOf(RenditionSource.Original)
            if (original != null && p.loadedUri == original) {
                onPlaybackError(original, androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)
                if (_state.value.unplayableFormat) p.pause()
            }
        }
    }
    val scrub = ScrubPreviewer(http, app.cacheDir)
    private var pendingScrub: Triple<String, String?, String?>? = null
    private var scrubJob: Job? = null

    private val session: ViewerSession = ViewerSession(app, viewModelScope, repo, player)
    private val _state = session.state
    val state: StateFlow<ViewerState> = _state.asStateFlow()
    private val _messages = session.messages
    val messages = _messages.asSharedFlow()

    val settings = settingsStore.settings
    private val renditionsProbe = Renditions(http, viewModelScope)
    private val comments = ViewerComments(session, saved, settings, transfers, transferManager, activityWatch, http)
    private val metadata = ViewerMetadata(session)
    private val actions = ViewerFileActions(session, transferManager)
    private val transcriptions = ViewerTranscriptions(session)
    val composer: StateFlow<ComposerState> = comments.composer
    fun updateSettings(block: (AppSettings) -> AppSettings) = settingsStore.update(block)

    private var lastMetered: Boolean? = null
    private val connectivityManager: ConnectivityManager? =
        runCatching { app.getSystemService(ConnectivityManager::class.java) }.getOrNull()
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            viewModelScope.launch {
                if (!waitingForNetwork) return@launch
                // A new connection gets all the attempts: the first request on it often still fails.
                recovery.reset()
                refreshAndResume(0)
            }
        }

        override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
            val meteredNow = !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val prev = lastMetered
            lastMetered = meteredNow
            if (prev != null && prev != meteredNow && settings.value.quality == PlaybackQuality.Auto) {
                viewModelScope.launch {
                    // It may start playing: not with the app in the background.
                    awaitForeground()
                    reevaluateQuality()
                }
            }
        }
    }

    private suspend fun awaitForeground() {
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentStateFlow
            .first { it.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) }
    }

    init {
        runCatching { connectivityManager?.registerDefaultNetworkCallback(networkCallback) }
    }

    private val _view = MutableStateFlow(ViewOptions())
    val view = _view.asStateFlow()
    fun setView(o: ViewOptions) { _view.value = o }

    private var account: String by session::account
    private var bound = false
    private var pendingInitialCommentId: String? = null
    private var pendingInitialMs: Long? = null
    private var pendingInitialPause: Boolean = false
    private var initialCommentJob: Job? = null
    /** The asset this viewer was opened on (a version stack's id for a stack). */
    val boundAssetId: String get() = session.boundId
    /** "file" or "version_stack": what the viewer was opened on. */
    val boundType: String get() = session.boundType
    private var fileJob: Job? = null

    private fun clearPendingInitial() {
        initialCommentJob?.cancel()
        initialCommentJob = null
        pendingInitialCommentId = null
        pendingInitialMs = null
        pendingInitialPause = false
    }

    fun bind(
        accountId: String,
        assetId: String,
        type: String,
        initialCommentId: String? = null,
        initialMs: Long? = null,
    ) {
        if (bound) return
        bound = true
        account = accountId
        session.boundId = assetId
        session.boundType = type
        pendingInitialCommentId = initialCommentId
        pendingInitialMs = initialMs
        pendingInitialPause = initialMs != null
        player.setLoop(settings.value.loopPlayback)
        viewModelScope.launch { runCatching { repo.me() }.onSuccess { me -> _state.update { it.copy(me = me) } } }
        // Apply deep-linked comment selection once the file's comments arrive, then stop collecting.
        if (initialCommentId != null) {
            initialCommentJob?.cancel()
            initialCommentJob = viewModelScope.launch {
                val settled = _state.first { s ->
                    val targetId = pendingInitialCommentId ?: return@first true
                    val found = s.comments.any { c -> c.id == targetId || c.replies.any { r -> r.id == targetId } }
                    found || !s.commentsRefreshing
                }
                val targetId = pendingInitialCommentId ?: return@launch
                val match = settled.comments.firstOrNull { c ->
                    c.id == targetId || c.replies.any { r -> r.id == targetId }
                }
                pendingInitialCommentId = null
                if (match != null) {
                    if (player.loadedUri == null) {
                        // Comments arrived before repo.file() loaded the player: stash the seek
                        // position and pause flag so startPlayback() loads straight at startMs paused.
                        session.commentMs(match)?.let {
                            pendingInitialMs = it
                            pendingInitialPause = true
                        }
                        _state.update {
                            it.copy(selectedCommentId = match.id, pdfPage = match.page ?: it.pdfPage)
                        }
                    } else {
                        pendingInitialMs = null
                        pendingInitialPause = false
                        selectComment(match)
                    }
                } else {
                    pendingInitialPause = pendingInitialMs != null
                }
            }
        }
        if (type == "version_stack") {
            val stashedStackName = repo.stashed(assetId)?.takeIf { it.isVersionStack }?.name?.takeIf { it.isNotBlank() }
            if (stashedStackName != null) _state.update { it.copy(stackName = stashedStackName) }
            viewModelScope.launch {
                repo.versions(accountId, assetId).collect { r ->
                    // The API lists the stack head-first and that order is user-editable
                    // (reorder), so keep it rather than sorting by date. Oldest first here.
                    val versions = r.data.orEmpty().asReversed().toList()
                    _state.update { it.copy(versions = versions, error = if (versions.isEmpty()) r.error else null) }
                    if (!r.loading && versions.isNotEmpty()) {
                        val projectId = versions.last().projectId
                        val stackName = _state.value.displayName.ifBlank { versions.last().name }
                        if (projectId.isNotBlank()) {
                            activityWatch.watchStack(accountId, projectId, assetId, stackName, versions.size)
                        }
                    }
                    // Open the head; if that came from the cache and the fresh list has a newer head
                    // (uploaded elsewhere), follow it, unless the user already picked a version.
                    val head = versions.lastOrNull()
                    val current = _state.value.file?.id
                    if (head != null && (current == null || (!r.loading && current == autoHead && head.id != current))) {
                        autoHead = head.id
                        selectFile(head.id)
                    }
                    if (!r.loading && versions.isEmpty()) {
                        _state.update {
                            it.copy(
                                loading = false,
                                fileLoaded = true,
                                error = r.error ?: session.str(R.string.viewer_msg_empty_stack),
                            )
                        }
                    }
                }
            }
        } else {
            selectFile(assetId)
        }
    }

    /**
     * Swiping to another image of the folder: the same viewer shows it, so the bars, info and
     * comments stay in place and only their content changes.
     */
    fun showSibling(asset: Asset) {
        if (asset.id == _state.value.file?.id || session.boundType != "file") return
        clearPendingInitial()
        repo.stash(asset)
        session.boundId = asset.id
        selectFile(asset.id)
    }

    /** The version opened by itself as the stack's head, until the user picks one. */
    private var autoHead: String? = null

    fun selectVersion(asset: Asset) {
        if (asset.id == _state.value.file?.id) return
        clearPendingInitial()
        autoHead = null
        selectFile(asset.id)
    }

    private fun selectFile(fileId: String) {
        val offline = transfers.download(fileId)?.takeIf { it.state == TransferState.Done }?.localPath
            ?.takeIf { File(it).exists() }
        _state.update {
            it.copy(
                file = it.versions.firstOrNull { v -> v.id == fileId } ?: it.file?.takeIf { f -> f.id == fileId }
                    ?: repo.stashed(fileId)?.takeIf { a -> a.isFile },
                offlinePath = offline,
                loading = true,
                fileLoaded = false,
                error = null,
                comments = emptyList(),
                commentsLoading = true,
                commentsRefreshing = true,
                selectedCommentId = null,
                preparing = false,
                mediaUnavailable = false,
                unplayableFormat = false,
            )
        }
        comments.resetComposer()
        transcriptions.reset()
        // Each version gets its own playback recoveries.
        recoveryJob?.cancel()
        recovery.reset()
        waitingForNetwork = false
        failedSources.clear()
        loadedSource = null
        fileJob?.cancel()
        preparingJob?.cancel()
        scrubJob?.cancel()
        pendingScrub = null
        metadata.load(fileId) { updated ->
            renditionsProbe.refreshOriginal(updated)
            reevaluateQuality()
        }
        fileJob = viewModelScope.launch {
            repo.file(account, fileId).collect { r ->
                r.data?.let { data ->
                    // With the codec and size metadata already loaded: they decide what can play.
                    val f = metadata.withMeta(data)
                    if (_state.value.file?.id != f.id) {
                        dev.finalish.core.util.AppLog.i(
                            "Viewer: ${f.kind} .${f.name.substringAfterLast('.', "")} id=${f.id} project=${f.projectId} type=${f.mediaType} size=${f.fileSize} status=${f.media.status}",
                        )
                    }
                    _state.update { it.copy(file = f) }
                    loadAccess(f.projectId)
                    if (f.kind == MediaKind.Video || f.kind == MediaKind.Audio) {
                        transcriptions.load(f.id)
                    }
                    // The cached copy's signed links may have expired: play from the fresh one (or
                    // from the cache once the refresh failed). An offline copy plays at once.
                    if (_state.value.offlinePath != null) startPlayback(f)
                    else if (!r.loading) {
                        // The disk cache keeps no signed links: with the refresh failed (no network),
                        // its copy can't play, but that doesn't mean Frame.io withholds the media.
                        // Keep asking for the file, and play once the links come.
                        val playable = f.kind == MediaKind.Video || f.kind == MediaKind.Audio || f.kind == MediaKind.Image
                        if (playable && f.media.mediaLinks?.withoutUrls == true) waitForRendition(f.id, preparing = false) else startPlayback(f)
                    }
                }
                _state.update {
                    it.copy(
                        loading = r.loading && r.data == null,
                        fileLoaded = !r.loading && r.error == null && r.data != null && r.data.media.mediaLinks?.withoutUrls != true,
                        error = if (r.data == null) r.error else null,
                    )
                }
            }
        }
        comments.load(fileId)
    }

    private fun startPlayback(f: Asset) {
        renditionsProbe.probe(f) { viewModelScope.launch { reevaluateQuality() } }
        val local = _state.value.offlinePath
        // Defer scrub-proxy download/decode until the player is ready or the user starts dragging
        // the timeline, and never fall back to downloading a heavy 720p efficient stream over the
        // network when the tiny 180p proxy isn't available.
        pendingScrub = if (f.kind == MediaKind.Video) {
            val proxyUrl = f.mediaLinks?.video180?.streamUrl?.takeIf {
                settingsStore.settings.value.scrubOnMobileData || !isMetered()
            }
            if (local != null || proxyUrl != null) Triple(f.id, proxyUrl, local) else null
        } else null
        if (f.kind == MediaKind.Image) {
            val unavailable = mediaState(f, hasLink = local != null || imageStreamUrl(f) != null) == MediaState.Unavailable
            if (unavailable) dev.finalish.core.util.AppLog.i("No image link although ${f.media.status}: media withheld")
            _state.update { it.copy(mediaUnavailable = unavailable) }
            return
        }
        if (f.kind != MediaKind.Video && f.kind != MediaKind.Audio) return
        val url = local?.let { "file://$it" } ?: pickStreamUrl(f) ?: run {
            dev.finalish.core.util.AppLog.i("No playable link (${f.media.mediaType}, status=${f.media.status})")
            when (mediaState(f, hasLink = false)) {
                MediaState.Preparing -> waitForRendition(f.id)
                MediaState.Unavailable -> {
                    // The version opened before this one would play on behind the card.
                    player.pause()
                    if (isUnplayableProFormatOnly(f)) {
                        preparingJob?.cancel()
                        _state.update { it.copy(preparing = false, mediaUnavailable = false, unplayableFormat = true) }
                    } else {
                        showUnavailable()
                    }
                }
                MediaState.Ready -> Unit
            }
            return
        }
        preparingJob?.cancel()
        _state.update { it.copy(preparing = false, mediaUnavailable = false, unplayableFormat = false) }
        val jumpMs = pendingInitialMs
        val startPaused = pendingInitialPause || jumpMs != null || pendingInitialCommentId != null
        pendingInitialMs = null
        pendingInitialPause = false
        val auto = settings.value.autoplay && f.kind == MediaKind.Video && !startPaused
        loadedSource = f.sourceOf(url)
        player.load(url, startMs = jumpMs ?: 0L, autoplay = auto)
    }

    /** Re-evaluates the chosen rendition after probe() resolves heights or network metered state changes. */
    private fun reevaluateQuality() {
        val f = _state.value.file ?: return
        if (_state.value.offlinePath != null || f.kind != MediaKind.Video) return
        val desired = pickStreamUrl(f) ?: return
        val source = f.sourceOf(desired)
        if (_state.value.unplayableFormat || _state.value.mediaUnavailable) {
            // Nothing could play on mobile data (Auto doesn't stream originals there): on Wi-Fi it can.
            // The player may still hold the version opened before this one.
            if (source !in failedSources) startPlayback(f)
            return
        }
        if (player.loadedUri == null) return
        if (desired != player.loadedUri && source !in failedSources) {
            loadedSource = source
            player.load(desired, autoplay = player.isPlaying)
        }
    }

    private var preparingJob: Job? = null

    private var accessProject: String? = null

    /** Reads the user's role on [projectId] once, for the "⋯" menu. */
    private fun loadAccess(projectId: String) {
        if (projectId.isBlank() || projectId == accessProject) return
        accessProject = projectId
        // Known this session: right away, so a viewer never sees the composer or menus flash in.
        repo.cachedFileAccess(account, projectId)?.let { a -> _state.update { it.copy(access = a) }; return }
        viewModelScope.launch {
            val access = repo.fileAccess(account, projectId)
            _state.update { it.copy(access = access) }
        }
    }

    /** Processing is over and still no link: Frame.io withholds the media, so there's nothing to wait for. */
    private fun showUnavailable() {
        preparingJob?.cancel()
        _state.update { it.copy(preparing = false, mediaUnavailable = true) }
    }

    /**
     * Polls the file until Frame.io has a playable rendition, then starts playback by itself.
     * [preparing] shows "Frame.io is preparing…" meanwhile; without it the stage just waits (for
     * links the disk cache doesn't keep), until the file says it is still being prepared.
     */
    private fun waitForRendition(fileId: String, preparing: Boolean = true) {
        if (preparing) _state.update { it.copy(preparing = true) }
        if (preparingJob?.isActive == true) return
        preparingJob = viewModelScope.launch {
            while (true) {
                delay(8_000)
                // Nobody is looking (app in the background): wait to be back before asking again.
                awaitForeground()
                val f = metadata.withMeta(runCatching { repo.fileNow(account, fileId) }.getOrNull() ?: continue)
                if (_state.value.file?.id != fileId) return@launch
                // Back online after opening the file without a connection: nothing if already loaded.
                if (f.kind == MediaKind.Video || f.kind == MediaKind.Audio) transcriptions.load(f.id)
                val hasLink = if (f.kind == MediaKind.Image) imageStreamUrl(f) != null else pickStreamUrl(f) != null
                when (mediaState(f, hasLink = hasLink)) {
                    MediaState.Ready -> {
                        _state.update { it.copy(file = f, preparing = false) }
                        startPlayback(f)
                        return@launch
                    }
                    // Transcoding finished or failed without a playable link: stop polling.
                    MediaState.Unavailable -> {
                        val unplayable = isUnplayableProFormatOnly(f)
                        _state.update {
                            it.copy(
                                file = f,
                                preparing = false,
                                mediaUnavailable = !unplayable,
                                unplayableFormat = unplayable,
                            )
                        }
                        return@launch
                    }
                    MediaState.Preparing -> _state.update { it.copy(file = f, preparing = true) }
                }
            }
        }
    }

    fun setQuality(q: PlaybackQuality) {
        settingsStore.update { it.copy(quality = q) }
        val f = _state.value.file ?: return
        if (_state.value.offlinePath != null) return
        val url = pickStreamUrl(f, q) ?: return
        viewModelScope.launch {
            kotlinx.coroutines.delay(50)
            val source = f.sourceOf(url)
            source?.let { failedSources -= it }
            if (recoveryJob?.isActive == true || player.error != null) {
                // Mid-recovery: the links at hand may be the ones that failed.
                loadedSource = source
                recovery.reset()
                refreshAndResume(0)
                return@launch
            }
            loadedSource = source
            player.load(url, autoplay = player.isPlaying)
        }
    }

    private fun pickStreamUrl(f: Asset, quality: PlaybackQuality = settings.value.quality): String? =
        renditionsProbe.pickStreamUrl(f, quality, ::isMetered)

    /** Renditions the API exposes for this file, with their real decoded heights. */
    val renditions: StateFlow<List<Rendition>> = renditionsProbe.list

    /** The rendition playing now (Auto resolved to the one it picked); null offline or before load. */
    fun activeRendition(): Rendition? {
        val f = _state.value.file ?: return null
        if (_state.value.offlinePath != null) return null
        // What the player has, which after a fallback isn't what the setting asks for.
        val source = loadedSource ?: f.sourceOf(pickStreamUrl(f)) ?: return null
        return renditions.value.firstOrNull { it.source == source }
    }

    /** Called when the decoder reports a size, so a rendition the URL didn't name gets labelled. */
    fun onPlayingHeight(nominal: Int) {
        if (nominal <= 0) return
        val active = activeRendition() ?: return
        if (active.height == null && active.source != RenditionSource.Original) renditionsProbe.setHeight(active.source, nominal)
    }

    private fun isMetered(): Boolean {
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
        return cm.isActiveNetworkMetered
    }

    fun fps(): Double = session.fps()
    fun commentMs(c: Comment): Long? = session.commentMs(c)

    // ---- UI state -----------------------------------------------------------

    fun setTab(t: PanelTab) {
        _state.update { it.copy(tab = t) }
        if (t == PanelTab.Transcript) transcriptions.ensureCuesLoaded()
    }
    fun setFilter(f: CommentFilter) = _state.update { it.copy(filter = f) }
    fun setPdfPage(p: Int) = _state.update { it.copy(pdfPage = p) }

    fun selectComment(c: Comment?) {
        if (c != null) {
            session.commentMs(c)?.let {
                player.pause()
                player.seekTo(it)
            }
        }
        _state.update { it.copy(selectedCommentId = c?.id, pdfPage = c?.page ?: it.pdfPage) }
    }

    fun clearSelection() = _state.update { it.copy(selectedCommentId = null) }

    /** Jumps to the previous ([delta] < 0) or next ([delta] > 0) timed comment on the timeline. */
    fun stepComment(delta: Int) {
        val target = adjacentTimedComment(
            comments = _state.value.visibleComments,
            selectedId = _state.value.selectedCommentId,
            positionMs = player.positionMs,
            commentMs = session::commentMs,
            delta = delta,
        ) ?: return
        selectComment(target)
    }

    /**
     * Reorders a version inside its stack. [above] means "place after this one"
     * (newer), [below] means "place before this one" (older), mirroring the API.
     */
    fun reorderVersion(file: Asset, above: Asset?, below: Asset?) {
        if (session.boundType != "version_stack") return
        val list = _state.value.versions.toMutableList()
        list.remove(file)
        val target = when {
            above != null -> list.indexOf(above) + 1
            below != null -> list.indexOf(below)
            else -> return
        }.coerceIn(0, list.size)
        list.add(target, file)
        val before = _state.value.versions
        _state.update { it.copy(versions = list) }
        viewModelScope.launch {
            _messages.report({ session.str(R.string.viewer_msg_version_order_updated) }) {
                repo.reorderVersion(account, session.boundId, file.id, above = above?.id, below = below?.id)
            }
                .onSuccess { headFirst ->
                    // Trust the server's order, keeping our cached objects when present.
                    // If the response was paginated (fewer items than the stack), reload all pages via versionsNow().
                    val byId = list.associateBy { it.id }
                    val confirmed = headFirst.asReversed().mapNotNull { byId[it.id] }
                    if (confirmed.size == list.size) {
                        _state.update { it.copy(versions = confirmed) }
                    } else {
                        val full = runCatching { repo.versionsNow(account, session.boundId) }.getOrNull()
                        if (full != null && full.isNotEmpty()) {
                            val merged = full.asReversed().map { v -> byId[v.id] ?: v }
                            _state.update { it.copy(versions = merged) }
                        }
                    }
                    // "Make current version": follow the new head of the stack.
                    if (_state.value.versions.lastOrNull()?.id == file.id && _state.value.file?.id != file.id) {
                        _state.value.versions.lastOrNull()?.let(::selectVersion)
                    }
                }
                .onFailure { _state.update { s -> s.copy(versions = before) } }
        }
    }

    /**
     * Removes a version from the stack (it becomes a separate file in the stack's folder). If it was
     * on screen, the viewer moves to the stack's current version.
     */
    fun removeFromStack(file: Asset) {
        if (session.boundType != "version_stack") return
        val before = _state.value.versions
        if (before.size < 2 || file !in before) return
        val rest = before - file
        _state.update { it.copy(versions = rest) }
        viewModelScope.launch {
            _messages.report({ _: String -> session.str(R.string.viewer_msg_version_removed_from_stack) }) {
                repo.removeFromStack(account, session.boundId, file.id)
            }
                .onSuccess { if (_state.value.file?.id == file.id) selectVersion(rest.last()) }
                .onFailure { _state.update { s -> s.copy(versions = before) } }
        }
    }

    /** Whether the viewer was opened on a version stack (which can be unstacked). */
    val onStack: Boolean get() = session.boundType == "version_stack"
    fun unstack() = actions.unstack()

    val accountId: String get() = account

    // ---- Comments and composer (ViewerComments) -----------------------------

    /** Polls comments so feedback from teammates appears live. Local optimistic comments are kept. */
    fun refreshComments() = comments.refresh()
    fun setText(t: String) = comments.setText(t)
    fun toggleAttachTime() = comments.toggleAttachTime()
    fun toggleRange() = comments.toggleRange()
    fun onComposerFocus(focused: Boolean) = comments.onComposerFocus(focused)
    fun composerTimeMs(): Long = comments.composerTimeMs()
    fun toggleDrawing() = comments.toggleDrawing()
    fun setTool(t: DrawTool) = comments.setTool(t)
    fun setColor(c: Color) = comments.setColor(c)
    fun addShape(s: Shape) = comments.addShape(s)
    fun undoShape() = comments.undoShape()
    fun redoShape() = comments.redoShape()
    fun clearShapes() = comments.clearShapes()
    fun togglePlacingAnchor() = comments.togglePlacingAnchor()
    fun placeAnchor(o: Offset) = comments.placeAnchor(o)
    fun clearAnchor() = comments.clearAnchor()
    fun startEdit(c: Comment) = comments.startEdit(c)
    fun retimeEditing() = comments.retimeEditing()
    fun cancelEdit() = comments.cancelEdit()
    fun requestComposerFocus(pause: Boolean = true) = comments.requestComposerFocus(pause)
    fun send() = comments.send()
    fun retryComment(c: Comment) = comments.retryComment(c)
    fun addAttachments(uris: List<android.net.Uri>) = comments.addAttachments(uris)
    fun removeAttachment(a: PendingAttachment) = comments.removeAttachment(a)
    fun deleteAttachment(c: Comment, attachmentId: String) = comments.deleteAttachment(c, attachmentId)
    fun toggleComplete(c: Comment) = comments.toggleComplete(c)
    fun deleteComment(c: Comment) = comments.deleteComment(c)

    // ---- Transcriptions & Captions (ViewerTranscriptions) -------------------

    fun toggleCaptions() = transcriptions.toggleCaptions()
    fun setCaptionsEnabled(enabled: Boolean) = transcriptions.setCaptionsEnabled(enabled)
    fun selectTranscriptTrack(trackId: String, enableCaptions: Boolean? = null) =
        transcriptions.selectTrack(trackId, enableCaptions)
    fun selectTranscriptLocale(locale: String?) = transcriptions.selectLocale(locale)
    fun setTranscriptQuery(query: String) = transcriptions.setQuery(query)
    fun seekToTranscriptCue(cue: dev.finalish.core.media.TranscriptCue) = transcriptions.seekToCue(cue)
    fun refreshTranscriptions() = transcriptions.refresh()
    fun retryTranscriptCues() = transcriptions.ensureCuesLoaded(force = true)
    fun exportTranscript(format: TranscriptExportFormat) = transcriptions.export(format)

    // ---- Metadata (ViewerMetadata) ------------------------------------------

    /** Project members (plus the uploader) to resolve and pick users in metadata fields. */
    val people: StateFlow<List<User>> = metadata.people
    fun loadPeople() = metadata.loadPeople()
    fun setSelect(field: MetadataField, option: SelectOption?) = metadata.setSelect(field, option)
    fun setRating(field: MetadataField, rating: Int) = metadata.setRating(field, rating)
    fun setText(field: MetadataField, text: String) = metadata.setText(field, text)
    fun setNumber(field: MetadataField, n: Double?) = metadata.setNumber(field, n)
    fun setToggle(field: MetadataField, b: Boolean) = metadata.setToggle(field, b)
    fun setMultiSelect(field: MetadataField, options: List<SelectOption>) = metadata.setMultiSelect(field, options)
    fun setUsers(field: MetadataField, ids: List<String>) = metadata.setUsers(field, ids)
    fun setDate(field: MetadataField, iso: String?) = metadata.setDate(field, iso)

    // ---- File actions (ViewerFileActions) -----------------------------------

    val projectShares: StateFlow<List<Share>?> = actions.projectShares
    /** Fires when the file is gone (deleted here): the viewer closes. */
    val closed: SharedFlow<Unit> = actions.closed
    fun downloadStill(includeAnnotations: Boolean = false, frameComments: List<Comment> = emptyList()) {
        val shapes = if (includeAnnotations) {
            frameComments.flatMap { AnnotationCodec.decode(it.annotation) } + composer.value.shapes
        } else emptyList()
        val anchors = if (includeAnnotations) {
            frameComments.mapNotNull { it.anchor?.let { a -> Offset(a.x, a.y) } } + listOfNotNull(composer.value.anchor)
        } else emptyList()
        actions.downloadStill(includeAnnotations = includeAnnotations, shapes = shapes, anchors = anchors)
    }
    fun loadProjectShares() = actions.loadProjectShares()
    fun addToShare(share: Share, singleVersion: Boolean = false) = actions.addToShare(share, singleVersion)
    suspend fun projectLocation(): Triple<String, String, String>? = actions.projectLocation()
    suspend fun projectRoot(): String? = actions.projectRoot()
    fun copyTo(folderId: String, folderName: String) = actions.copyTo(folderId, folderName)
    fun duplicate() = actions.duplicate()
    fun rename(name: String) = actions.rename(name)
    fun delete() = actions.delete()
    fun moveTo(folderId: String, folderName: String) = actions.moveTo(folderId, folderName)
    fun saveToDevice() = actions.saveToDevice()
    fun openWith(activityContext: android.content.Context) = actions.openWith(activityContext)
    fun downloadForOffline() = actions.downloadForOffline()
    fun uploadNewVersion(uri: android.net.Uri) = actions.uploadNewVersion(uri)
    fun removeOffline() = actions.removeOffline()

    /** The player failed on [failed]; true when there is no error to show. */
    private fun onPlaybackError(failed: String?, errorCode: Int, httpStatus: Int? = null): Boolean {
        val f = _state.value.file ?: return false
        val offline = _state.value.offlinePath != null && failed?.startsWith("file:") == true
        when (val step = if (offline) RecoveryStep.StepDown else recovery.onError(errorCode, httpStatus)) {
            is RecoveryStep.Refresh -> {
                // A delay means no connection (see PlaybackRecovery), not a link that expired.
                waitingForNetwork = step.delayMs > 0
                refreshAndResume(step.delayMs)
                return false
            }
            RecoveryStep.GiveUp -> {
                waitingForNetwork = true
                return false
            }
            RecoveryStep.StepDown -> Unit
        }
        (f.sourceOf(failed) ?: loadedSource)?.let { failedSources += it }
        val fallback = nextFallbackUrl(f, failed, renditionsProbe.isOriginalPlayable(f), failedSources.mapNotNull { f.urlOf(it) }.toSet())
            ?: untriedUrl(f)
        if (fallback != null) {
            dev.finalish.core.util.AppLog.i("Playback stream failed; falling back to next rendition")
            loadedSource = f.sourceOf(fallback)
            player.reload(fallback, player.currentPositionMs, play = player.playWhenReady)
            return true
        }
        if (isUnplayableProFormatOnly(f)) {
            _state.update { it.copy(unplayableFormat = true, preparing = false) }
            return true
        }
        return false
    }

    /** Anything left to play once the fallback chain is over, also above the quality that failed. */
    private fun untriedUrl(f: Asset): String? =
        listOf(RenditionSource.HighQuality, RenditionSource.Efficient, RenditionSource.H264180, RenditionSource.Original)
            .filter { it !in failedSources && (it != RenditionSource.Original || f.kind == MediaKind.Audio || renditionsProbe.isOriginalPlayable(f)) }
            .firstNotNullOfOrNull { f.urlOf(it) }

    /** Signed links expire and connections drop: fetch fresh links and go on with the same rendition, from the same spot. */
    private fun refreshAndResume(delayMs: Long) {
        val fileId = _state.value.file?.id ?: return
        recoveryJob?.cancel()
        recoveryJob = viewModelScope.launch {
            delay(delayMs)
            val fresh = dev.finalish.core.util.runCatchingCancellable { repo.fileNow(account, fileId) }.getOrElse { e ->
                if (!e.isTransient()) return@launch
                // Still no connection (or Frame.io down): counts as one more failed attempt.
                waitingForNetwork = true
                val next = recovery.onError(androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
                if (next is RecoveryStep.Refresh) refreshAndResume(next.delayMs)
                return@launch
            }
            // The user may have switched versions meanwhile.
            if (_state.value.file?.id != fileId) return@launch
            val f = metadata.withMeta(fresh)
            _state.update { it.copy(file = f) }
            val url = loadedSource?.let { f.urlOf(it) } ?: pickStreamUrl(f) ?: return@launch
            val position = player.currentPositionMs
            dev.finalish.core.util.AppLog.i("Playback recovery at ${position}ms")
            loadedSource = f.sourceOf(url)
            player.reload(url, position, play = player.playWhenReady)
        }
    }

    /** Lazily starts preparing scrub thumbnails (called on player STATE_READY or first timeline drag). */
    fun ensureScrubPrepared() {
        val (fileId, proxyUrl, localPath) = pendingScrub ?: return
        if (scrubJob?.isActive == true) return
        pendingScrub = null
        scrubJob = viewModelScope.launch {
            scrub.prepare(fileId, proxyUrl, localPath)
        }
    }

    override fun onCleared() {
        runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
        scrubJob?.cancel()
        scrub.close()
        player.release()
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                val app = application
                val c = container
                ViewerViewModel(
                    app, createSavedStateHandle(), c.repository, c.settings, c.transfers, c.transferManager,
                    c.activityWatch, c.baseHttp,
                ) { PlayerController(app) }
            }
        }
    }
}

/**
 * Picks the previous ([delta] < 0) or next ([delta] > 0) timed comment relative to either the
 * currently selected comment (when the playhead is still near it) or the current [positionMs].
 */
internal fun adjacentTimedComment(
    comments: List<Comment>,
    selectedId: String?,
    positionMs: Long,
    commentMs: (Comment) -> Long?,
    delta: Int,
): Comment? {
    if (delta == 0) return null
    val timed = comments.mapNotNull { c -> commentMs(c)?.let { ms -> c to ms } }
        .sortedWith(compareBy<Pair<Comment, Long>>({ it.second }, { it.first.createdAt.orEmpty() }, { it.first.id }))
    if (timed.isEmpty()) return null
    val selectedIdx = selectedId?.let { id -> timed.indexOfFirst { it.first.id == id } }?.takeIf { it >= 0 }
    if (selectedIdx != null && kotlin.math.abs(timed[selectedIdx].second - positionMs) <= 500L) {
        val nextIdx = (selectedIdx + if (delta > 0) 1 else -1).coerceIn(0, timed.lastIndex)
        return timed[nextIdx].first
    }
    return if (delta > 0) {
        timed.firstOrNull { it.second > positionMs + 250L }?.first ?: timed.first().first
    } else {
        timed.lastOrNull { it.second < positionMs - 250L }?.first ?: timed.last().first
    }
}
