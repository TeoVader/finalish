package dev.finalish.ui.browser

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.finalish.core.data.FrameioRepository
import dev.finalish.core.data.SettingsStore
import dev.finalish.core.transfer.TransferManager
import dev.finalish.core.transfer.TransferStore
import dev.finalish.ui.application
import dev.finalish.ui.container
import dev.finalish.ui.messageFlow
import dev.finalish.ui.report
import dev.finalish.R
import dev.finalish.core.data.BrowseLayout
import dev.finalish.core.data.Remote
import dev.finalish.core.data.SortOrder
import dev.finalish.core.model.Asset
import dev.finalish.core.network.userMessage
import dev.finalish.core.transfer.TransferState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import dev.finalish.core.transfer.FolderUploadPlan
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class FolderViewModel(
    app: Application,
    private val saved: SavedStateHandle,
    private val repo: FrameioRepository,
    private val settingsStore: SettingsStore,
    private val transfers: TransferStore,
    private val transferManager: TransferManager,
) : AndroidViewModel(app) {
    private val res get() = getApplication<Application>().resources
    private fun str(@StringRes id: Int, vararg args: Any) = if (args.isEmpty()) res.getString(id) else res.getString(id, *args)
    private fun plural(id: Int, n: Int) = res.getQuantityString(id, n, n)

    private val _remote = MutableStateFlow<Remote<List<Asset>>>(Remote.loading())
    val remote: StateFlow<Remote<List<Asset>>> = _remote.asStateFlow()

    private val _selection = MutableStateFlow<Set<String>>(emptySet())
    val selection = _selection.asStateFlow()

    // The search field, type chip and field filters survive the app being killed in the background.
    private val _filter = MutableStateFlow(saved.get<String>("filter").orEmpty())
    val filter = _filter.asStateFlow()

    private val _messages = messageFlow()
    val messages = _messages.asSharedFlow()

    val settings = settingsStore.settings

    val layout: StateFlow<BrowseLayout> = settings.map { it.layout }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), settings.value.layout)

    val sort: StateFlow<SortOrder> = settings.map { it.sort }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), settings.value.sort)

    val downloads = transfers.downloads

    private var account = ""
    private var folderId = ""
    private var job: Job? = null

    private val _kind = MutableStateFlow(saved.get<String>("kind")?.let { n -> KindFilter.entries.find { it.name == n } } ?: KindFilter.All)
    val kind = _kind.asStateFlow()
    fun setKind(k: KindFilter) { _kind.value = if (_kind.value == k) KindFilter.All else k }

    private val _filters = MutableStateFlow(
        saved.get<ArrayList<String>>("fieldFilters").orEmpty().mapNotNull { e ->
            val parts = e.split('\u0000')
            when (parts.size) {
                3 -> FilterOp.entries.find { it.name == parts[1] }?.let { FieldFilter(parts[0], it, parts[2]) }
                5 -> FilterOp.entries.find { it.name == parts[1] }?.let {
                    FieldFilter(parts[0], it, parts[2], displayValue = parts[3].ifEmpty { null }, fieldType = parts[4])
                }
                else -> null
            }
        },
    )

    init {
        viewModelScope.launch { _filter.collect { saved["filter"] = it } }
        viewModelScope.launch { _kind.collect { saved["kind"] = it.name } }
        viewModelScope.launch {
            _filters.collect { list ->
                saved["fieldFilters"] = ArrayList(
                    list.map { "${it.field}\u0000${it.op.name}\u0000${it.value}\u0000${it.displayValue.orEmpty()}\u0000${it.fieldType}" },
                )
            }
        }
    }
    /** Field filters ("Bitrate greater than 20"); for this visit only, like the official Filters. */
    val filters = _filters.asStateFlow()
    fun addFilter(f: FieldFilter) { _filters.update { it + f } }
    fun removeFilter(f: FieldFilter) { _filters.update { it - f } }
    fun clearFilters() { _filters.value = emptyList() }
    fun clearAllFilters() {
        _filter.value = ""
        _filters.value = emptyList()
        _kind.value = KindFilter.All
    }

    /** Subfolders' files for "Flatten folders" (null until loaded or when off). */
    private val _flat = MutableStateFlow<List<Asset>?>(null)
    private val _flatTruncated = MutableStateFlow(false)
    private var flatJob: Job? = null
    val flattening: StateFlow<Boolean> = combine(settings, _flat) { s, f -> s.flattenFolders && f == null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), false)

    /** True when the listing hit a pagination cap (2,000 items in folder or 40 folders / 500 files flattened). */
    val truncated: StateFlow<Boolean> = combine(settings, _remote, _flatTruncated) { s, r, flatTrunc ->
        if (s.flattenFolders) flatTrunc else r.truncated
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), false)

    private val _people = MutableStateFlow<List<dev.finalish.core.model.User>>(emptyList())
    private var peopleProject = ""

    /** Loads project members once so user metadata filters can offer real names and userIds. */
    fun loadPeople(projectId: String) {
        if (account.isBlank() || projectId.isBlank() || projectId == peopleProject) return
        peopleProject = projectId
        viewModelScope.launch {
            runCatching { repo.members(account, "projects", projectId).map { it.user }.filter { it.id != null } }
                .onSuccess { _people.value = it }
        }
    }

    /** Fields present on the folder's files, for the Filters / Sort / card-fields pickers. */
    val fields: StateFlow<List<FieldInfo>> = combine(_remote, _flat, _people) { r, flat, people ->
        fieldsIn(flat ?: r.data.orEmpty(), people)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    /** Visible items: folders first, filtered by the smart search field, the type chips and the field filters. */
    private fun arrange(all: List<Asset>, f: String, k: KindFilter, filters: List<FieldFilter>, s: dev.finalish.core.data.AppSettings): List<Asset> {
        val q = f.trim()
        val ranks: Map<String, Int>?
        val textFiltered = if (q.isBlank()) {
            ranks = null
            all
        } else {
            val map = HashMap<String, Int>(all.size)
            val kept = ArrayList<Asset>(all.size)
            for (a in all) {
                val r = searchRank(q, a)
                if (r != null) {
                    map[a.id] = r
                    kept.add(a)
                }
            }
            ranks = map
            kept
        }
        val filtered = textFiltered
            .filter { k == KindFilter.All || (!it.isFolder && k.matches(it)) }
            .filter { a -> filters.all { it.matches(a) } }
        val files = s.sortField?.let { fieldComparator(it, s.sortReversed) }
            ?: localOrder(s.sort).let { if (s.sortReversed) it.reversed() else it }
        return filtered.sortedWith(
            compareBy<Asset> { if (it.isFolder) 0 else 1 }
                .then { a, b ->
                    val rCmp = if (ranks != null) (ranks[a.id] ?: Int.MAX_VALUE).compareTo(ranks[b.id] ?: Int.MAX_VALUE) else 0
                    if (rCmp != 0) rCmp
                    else if (a.isFolder && b.isFolder) a.name.compareTo(b.name, ignoreCase = true)
                    else files.compare(a, b)
                },
        )
    }

    private fun searchRank(query: String, a: Asset): Int? {
        if (a.isFolder) return dev.finalish.core.util.SearchText.rank(query, a.name, a.creator?.displayName)
        val m = a.media
        val meta = a.effectiveMetadata()
        val ext = m.name.substringAfterLast('.', "").takeIf { it != m.name }
        val extra = ArrayList<String?>(meta.size + 6)
        if (m.name != a.name) extra.add(m.name)
        extra.add(ext)
        extra.add(m.mediaType)
        extra.add(a.creator?.displayName)
        if (m.creator?.displayName != a.creator?.displayName) extra.add(m.creator?.displayName)
        for (field in meta) {
            when (field.fieldType) {
                "select", "select_multi" -> field.selectedOptions.forEach { extra.add(it.displayName) }
                "text", "long_text", "" -> field.textValue?.let { extra.add(it) }
                else -> if (field.name.equals("Video Codec", ignoreCase = true) || field.name.equals("Audio Codec", ignoreCase = true)) {
                    field.textValue?.let { extra.add(it) }
                }
            }
        }
        return dev.finalish.core.util.SearchText.rank(query, a.name, *extra.toTypedArray())
    }

    private val _items = MutableStateFlow<List<Asset>>(emptyList())
    val items: StateFlow<List<Asset>> = _items.asStateFlow()

    init {
        viewModelScope.launch {
            combine(combine(_remote, _flat) { r, flat -> flat ?: r.data.orEmpty() }, _filter, _kind, _filters, settings) { all, f, k, fl, s ->
                arrange(if (s.flattenFolders) all.filterNot { it.isFolder } else all, f, k, fl, s)
            }.flowOn(Dispatchers.Default).collect { _items.value = it }
        }
        viewModelScope.launch {
            // Flatten on/off: load (or drop) the subfolders' files.
            settings.map { it.flattenFolders }.distinctUntilChanged().collect { on ->
                if (on) loadFlat()
                else {
                    flatJob?.cancel()
                    _flat.value = null
                    _flatTruncated.value = false
                }
            }
        }
    }

    private fun loadFlat() {
        if (account.isBlank()) return
        flatJob?.cancel()
        flatJob = viewModelScope.launch {
            runCatching { repo.descendantFilesResult(account, folderId, settings.value.sort) }
                .onSuccess { (items, truncated) ->
                    _flat.value = items
                    _flatTruncated.value = truncated
                }
                .onFailure {
                    // A newer load replacing this one isn't a failure.
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    _messages.emit(it.userMessage()); _flat.value = emptyList(); _flatTruncated.value = false
                }
        }
    }

    /** Each order's natural direction: A→Z, newest first, biggest first. Reversed by the direction switch. */
    private fun localOrder(order: SortOrder): Comparator<Asset> = when (order) {
        SortOrder.NameAsc -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        SortOrder.UpdatedDesc -> compareByDescending { it.updatedAt.orEmpty() }
        SortOrder.CreatedDesc -> compareByDescending { it.createdAt.orEmpty() }
        SortOrder.Type -> compareBy { it.kind.ordinal }
        SortOrder.SizeDesc -> compareByDescending { it.media.fileSize }
        // Files with a status first, grouped by it; unlabelled ones after.
        SortOrder.Status -> compareBy<Asset> { it.statusField?.textValue == null }.thenBy { it.statusField?.textValue.orEmpty() }
    }

    /** How many files fall in each chip (chips with zero are hidden). */
    val kindCounts: StateFlow<Map<KindFilter, Int>> = combine(_remote, _flat) { r, flat ->
        val all = flat ?: r.data.orEmpty()
        val files = all.filterNot { it.isFolder }
        KindFilter.entries.associateWith { k -> if (k == KindFilter.All) all.size else files.count(k::matches) }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyMap())

    /** Uploads into this folder that are still in flight. */
    val activeUploads = transfers.uploads.map { list ->
        // Imports from a link have no byte progress here; their card shows them as processing.
        list.filter { it.folderId == folderId && it.remoteSource == null && (it.state == TransferState.Running || it.state == TransferState.Queued) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    /** Whether the upload strip shows at all; its progress is collected by the strip alone. */
    val hasActiveUploads: StateFlow<Boolean> = activeUploads.map { it.isNotEmpty() }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), false)

    fun bind(accountId: String, folder: String) {
        if (accountId == account && folder == folderId) return
        account = accountId
        folderId = folder
        if (settings.value.flattenFolders) loadFlat()
        // Cached children go straight into the first frame, so the folder slides in already filled.
        repo.cachedChildren(accountId, folder, settings.value.sort)?.let {
            _remote.value = Remote.loading(it)
            _items.value = arrange(it, _filter.value, _kind.value, _filters.value, settings.value)
        }
        refresh()
        viewModelScope.launch {
            // Refresh after an upload into this folder completes: only a new Done counts, so a
            // failed or cancelled one next to an older finished upload doesn't reload the folder.
            var done = -1
            transfers.uploads.collect { list ->
                val now = list.count { it.folderId == folder && it.state == TransferState.Done }
                if (done in 0 until now) refresh()
                done = now
            }
        }
    }

    /** True only for refreshes the user asked for (pull-to-refresh), never for background polling. */
    private val _userRefreshing = MutableStateFlow(false)
    val userRefreshing = _userRefreshing.asStateFlow()

    /** Poll faster while files are still uploading or transcoding. */
    val hasProcessing: Boolean
        get() = current().any { it.isProcessing }

    /** What the grid shows: every file below this folder with "Flatten folders" on, else its children. */
    private fun current(): List<Asset> = _flat.value ?: _remote.value.data.orEmpty()

    /** [force]: after an edit, replace a load already in flight (it may predate the change). */
    fun refresh(order: SortOrder = settings.value.sort, user: Boolean = false, force: Boolean = false) {
        if (account.isBlank()) return
        if (user) {
            _userRefreshing.value = true
            reloadPreviews()
            if (settings.value.flattenFolders) loadFlat()
        }
        if (!user && !force && job?.isActive == true) return // a load is already in flight
        job?.cancel()
        // Background polls over a folder already on screen apply only the final result: the cached
        // and partial (first page) emissions in between would redraw the whole grid for nothing.
        val quiet = !user && _remote.value.data != null
        job = viewModelScope.launch {
            repo.children(account, folderId, order).collect { r ->
                if (quiet && r.loading) return@collect
                val shown = _remote.value.data
                // Keep current items visible while revalidating after an edit.
                _remote.value = if (r.data == null && r.error == null) r.copy(data = shown)
                else r.copy(data = r.data?.let { reuseUnchanged(shown, it, takeFreshLinks = !r.loading && urlsAreOld()) })
                if (!r.loading) _userRefreshing.value = false
            }
        }
    }

    /** When the cards' signed links were last taken from the server (0: never, e.g. only the disk cache). */
    private var linksFetchedAt = 0L

    private fun urlsAreOld(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (linksFetchedAt != 0L && now - linksFetchedAt < LINKS_MAX_AGE_MS) return false
        linksFetchedAt = now
        return true
    }

    /**
     * Keeps the instance already on screen for every asset that hasn't changed, so its card isn't
     * recomposed. Signed links rotate their query string on every load: those are ignored unless
     * [takeFreshLinks] (the shown ones are getting old).
     */
    private fun reuseUnchanged(shown: List<Asset>?, fresh: List<Asset>, takeFreshLinks: Boolean): List<Asset> {
        if (shown.isNullOrEmpty()) return fresh
        val byId = shown.associateBy { it.id }
        return fresh.map { n ->
            val o = byId[n.id]
            if (o != null && (o == n || (!takeFreshLinks && o.unsigned() == n.unsigned()))) o else n
        }
    }

    private val _previews = MutableStateFlow<Map<String, dev.finalish.core.model.FolderPreview>>(emptyMap())
    val previews = _previews.asStateFlow()
    private val requestedPreviews = mutableSetOf<String>()

    /** Re-fetches folder previews, bypassing the cache (all folders when [ids] is null). */
    private fun reloadPreviews(ids: Set<String>? = null) {
        val folders = _remote.value.data.orEmpty().filter { it.isFolder && (ids == null || it.id in ids) }
        folders.forEach { folder ->
            viewModelScope.launch {
                repo.folderPreview(account, folder, force = true)?.let { p -> _previews.update { it + (folder.id to p) } }
            }
        }
    }

    /** Copies/moves finish asynchronously on the server; refresh the target's card a little later. */
    private fun reloadPreviewSoon(folderId: String) = viewModelScope.launch {
        for (wait in listOf(2_500L, 10_000L)) {
            kotlinx.coroutines.delay(wait)
            reloadPreviews(setOf(folderId))
        }
    }

    fun toast(message: String) { _messages.tryEmit(message) }

    private val _versionCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val versionCounts = _versionCounts.asStateFlow()
    private val requestedCounts = mutableSetOf<String>()

    /** Loads a stack's version count for its "V3" badge, once per stack and change. */
    fun requestVersionCount(stack: Asset) {
        if (!requestedCounts.add("${stack.id}:${stack.updatedAt}")) return
        viewModelScope.launch {
            repo.versionCount(account, stack)?.let { n -> _versionCounts.update { it + (stack.id to n) } }
        }
    }

    fun requestPreview(folder: Asset) {
        if (!requestedPreviews.add(folder.id)) return
        viewModelScope.launch {
            repo.folderPreview(account, folder)?.let { p -> _previews.update { it + (folder.id to p) } }
        }
    }

    private val _shares = MutableStateFlow<List<dev.finalish.core.model.Share>?>(null)
    val shares = _shares.asStateFlow()
    private var sharesJob: Job? = null

    /** Project-level share links, shown at the project root. */
    private val _access = MutableStateFlow<dev.finalish.core.model.FileAccess?>(null)
    /**
     * What the user's role on the project allows; menus hide the rest. Null while it's read (the
     * session's cached value, if any, comes first), [FileAccess.Full] when the role is unknown.
     */
    val access: StateFlow<dev.finalish.core.model.FileAccess?> = _access.asStateFlow()

    fun loadAccess(projectId: String) {
        if (account.isBlank()) return
        repo.cachedFileAccess(account, projectId)?.let { _access.value = it; return }
        viewModelScope.launch { _access.value = repo.fileAccess(account, projectId) }
    }

    fun loadShares(projectId: String) {
        if (sharesJob?.isActive == true) return
        // Cached links first, so the section doesn't arrive late and push the folder down.
        if (_shares.value == null) repo.cachedShares(account, projectId)?.let { _shares.value = it }
        sharesJob = viewModelScope.launch {
            repo.shares(account, projectId).collect { r ->
                if (r.data != null) _shares.value = r.data else if (!r.loading) _shares.value = emptyList()
            }
        }
    }

    fun replaceShare(s: dev.finalish.core.model.Share) =
        _shares.update { list -> list?.map { if (it.id == s.id) s else it } }

    fun addToShare(share: dev.finalish.core.model.Share, assets: List<Asset>) {
        if (assets.isEmpty()) return
        clearSelection()
        viewModelScope.launch {
            if (assets.size == 1) {
                val a = assets.first()
                _messages.report({
                    str(R.string.viewer_msg_added_to_share, share.name ?: str(R.string.viewer_msg_share_fallback))
                }) {
                    repo.addToShare(account, share.id, a.id)
                }
            } else {
                val gate = Semaphore(4)
                val failed = coroutineScope {
                    assets.map { a ->
                        async {
                            gate.withPermit {
                                dev.finalish.core.util.runCatchingCancellable { repo.addToShare(account, share.id, a.id) }.exceptionOrNull()
                            }
                        }
                    }.awaitAll().filterNotNull()
                }
                if (failed.isNotEmpty()) {
                    _messages.emit(plural(R.plurals.shares_couldnt_add_items, failed.size))
                } else {
                    _messages.emit(str(R.string.shares_added_n_to_link, assets.size))
                }
            }
        }
    }

    fun updateSettings(block: (dev.finalish.core.data.AppSettings) -> dev.finalish.core.data.AppSettings) =
        settingsStore.update(block)

    fun setLayout(l: BrowseLayout) = settingsStore.update { it.copy(layout = l) }

    fun setSort(s: SortOrder) {
        settingsStore.update { it.copy(sort = s) }
        refresh(s)
    }

    fun setFilter(q: String) {
        _filter.value = q
    }

    fun toggleSelect(id: String) = _selection.update { if (id in it) it - id else it + id }
    fun clearSelection() { _selection.value = emptySet() }
    fun selectAll() { _selection.value = items.value.map { it.id }.toSet() }

    fun selected(): List<Asset> = current().filter { it.id in _selection.value }

    fun createFolder(name: String) = op(str(R.string.browser_msg_folder_created)) { repo.createFolder(account, folderId, name) }

    fun rename(asset: Asset, name: String) = op(str(R.string.browser_msg_renamed)) { repo.rename(account, asset, name) }

    fun delete(all: List<Asset>) {
        // The V4 API can't delete a version stack (404 on version_stacks/{id}): stacks are skipped and said so.
        val stacks = all.count { it.isVersionStack }
        val assets = all.filterNot { it.isVersionStack }
        if (stacks > 0) viewModelScope.launch { _messages.emit(plural(R.plurals.browser_msg_stacks_not_deleted, stacks)) }
        if (assets.isEmpty()) { clearSelection(); return }
        // Optimistic removal keeps the grid responsive.
        val ids = assets.map { it.id }.toSet()
        _remote.update { r -> r.copy(data = r.data?.filterNot { it.id in ids }) }
        _flat.update { list -> list?.filterNot { it.id in ids } }
        clearSelection()
        viewModelScope.launch {
            val gate = Semaphore(4)
            val results = coroutineScope {
                assets.map { a ->
                    async {
                        gate.withPermit {
                            dev.finalish.core.util.runCatchingCancellable { repo.delete(account, a) }
                        }
                    }
                }.awaitAll()
            }
            val succeeded = results.count { it.isSuccess }
            val failures = results.mapNotNull { it.exceptionOrNull() }
            val message = when {
                failures.isEmpty() -> if (succeeded == 1) str(R.string.browser_msg_deleted) else plural(R.plurals.browser_msg_deleted_many, succeeded)
                succeeded == 0 -> if (failures.size == 1) failures.first().userMessage() else plural(R.plurals.browser_msg_delete_failed, failures.size)
                else -> str(R.string.browser_msg_delete_partial, succeeded, failures.size)
            }
            _messages.emit(message)
            repo.invalidateFolder(account, folderId)
            refresh(force = true)
            if (settings.value.flattenFolders) loadFlat()
        }
    }

    fun move(assets: List<Asset>, destination: String) {
        val ids = assets.map { it.id }.toSet()
        _remote.update { r -> r.copy(data = r.data?.filterNot { it.id in ids }) }
        _flat.update { list -> list?.filterNot { it.id in ids } }
        op(plural(R.plurals.browser_msg_moved, assets.size)) {
            repo.moveAssets(account, assets, destination)
            reloadPreviewSoon(destination)
        }
    }

    fun copy(assets: List<Asset>, destination: String) =
        op(plural(R.plurals.browser_msg_copied, assets.size)) {
            repo.copyAssets(account, assets, destination)
            reloadPreviewSoon(destination)
        }

    /** Imports a file from a public URL straight into this folder (server-side transfer). */
    fun importFromUrl(url: String, name: String, folderName: String) = op(str(R.string.browser_msg_importing)) {
        val file = repo.importFromUrl(account, folderId, name, url)
        transferManager.trackImport(account, folderId, folderName, file.id, file.name.ifBlank { name }, url)
    }

    fun stackAsVersions(assets: List<Asset>) {
        val files = assets.filter { it.isFile }.sortedBy { it.createdAt }
        val stack = assets.singleOrNull { it.isVersionStack }
        if (stack != null) {
            op(str(R.string.browser_msg_added_to_stack)) { repo.addToStack(account, stack.id, files) }
        } else {
            op(str(R.string.browser_msg_stack_created)) { repo.stackVersions(account, folderId, files.map { it.id }) }
        }
    }

    /** Status and Rating for the selection: the fields and their options, read from one of its files. */
    data class BulkFields(
        val status: dev.finalish.core.model.MetadataField?,
        val rating: dev.finalish.core.model.MetadataField?,
        /** The other editable fields, with no value: the selected files may each have their own. */
        val others: List<dev.finalish.core.model.MetadataField> = emptyList(),
        /** Project members, to pick people in user fields. */
        val people: List<dev.finalish.core.model.User> = emptyList(),
    )

    private val _bulkFields = MutableStateFlow<Remote<BulkFields>>(Remote.loading())
    val bulkFields = _bulkFields.asStateFlow()

    /** The files whose metadata a selection changes: files, and each stack's current version. Folders are left out. */
    private suspend fun metadataTargets(assets: List<Asset>): List<String> = assets.mapNotNull { a ->
        when {
            a.isFile -> a.id
            a.isVersionStack -> a.headVersion?.id ?: repo.withThumbnail(account, a)?.headVersion?.id
            else -> null
        }
    }.distinct()

    fun loadBulkFields(assets: List<Asset>) {
        _bulkFields.value = Remote.loading()
        viewModelScope.launch {
            dev.finalish.core.util.runCatchingCancellable {
                val first = metadataTargets(assets.filterNot { it.isFolder }.take(1)).firstOrNull() ?: error(str(R.string.browser_bulk_no_files))
                val meta = repo.fullMetadata(account, first)
                val others = meta.filter { it.mutable && !it.isStatus && !it.isRating && !it.name.equals("Seen By", ignoreCase = true) }
                    .map { it.copy(value = null) }
                val people = if (others.none { it.fieldType in USER_FIELD_TYPES }) emptyList()
                else runCatching { repo.members(account, "projects", assets.first().projectId).map { it.user }.filter { it.id != null } }.getOrDefault(emptyList())
                BulkFields(meta.firstOrNull { it.isStatus && it.mutable }, meta.firstOrNull { it.isRating && it.mutable }, others, people)
            }
                .onSuccess { _bulkFields.value = Remote(data = it, loading = false) }
                .onFailure { _bulkFields.value = Remote(loading = false, error = it.userMessage()) }
        }
    }

    /** Sets (or with null clears) the status of every file in [assets]. */
    fun setBulkStatus(assets: List<Asset>, field: dev.finalish.core.model.MetadataField, option: dev.finalish.core.model.SelectOption?) =
        bulkUpdate(assets, R.plurals.browser_msg_status_set) { ids ->
            val value = kotlinx.serialization.json.JsonArray(listOfNotNull(option?.let { kotlinx.serialization.json.JsonPrimitive(it.id) }))
            repo.updateMetadata(account, assets.first().projectId, ids, field.definitionId, value)
        }

    /** Sets the rating of every file in [assets]; 0 removes it. */
    fun setBulkRating(assets: List<Asset>, field: dev.finalish.core.model.MetadataField, rating: Int) =
        bulkUpdate(assets, R.plurals.browser_msg_rating_set) { ids ->
            val projectId = assets.first().projectId
            // Clearing only goes one file at a time (see clearMetadata); setting takes them all at once.
            if (rating == 0) ids.forEach { repo.clearMetadata(account, projectId, it, field.definitionId) }
            else repo.updateMetadata(account, projectId, ids, field.definitionId, kotlinx.serialization.json.JsonPrimitive(rating))
        }

    /**
     * Sets any other field on every file in [assets]. [value] is what the API takes for the field's
     * type; an empty list clears it (per file for scalar fields, as [setBulkRating] does).
     */
    fun setBulkField(assets: List<Asset>, field: dev.finalish.core.model.MetadataField, value: kotlinx.serialization.json.JsonElement) =
        bulkUpdate(assets, R.plurals.browser_msg_field_set, keepSelection = true) { ids ->
            val projectId = assets.first().projectId
            val clearing = value is kotlinx.serialization.json.JsonArray && value.isEmpty()
            if (clearing && field.fieldType !in LIST_FIELD_TYPES) ids.forEach { repo.clearMetadata(account, projectId, it, field.definitionId) }
            else repo.updateMetadata(account, projectId, ids, field.definitionId, value)
        }

    private fun bulkUpdate(
        assets: List<Asset>,
        @androidx.annotation.PluralsRes message: Int,
        keepSelection: Boolean = false,
        block: suspend (List<String>) -> Unit,
    ) {
        viewModelScope.launch {
            _messages.report({ n: Int -> plural(message, n) }) {
                val ids = metadataTargets(assets)
                ids.chunked(100).forEach { block(it) }
                ids.size
            }
            if (!keepSelection) clearSelection()
            repo.invalidateFolder(account, folderId)
            refresh(force = true)
            if (settings.value.flattenFolders) loadFlat()
        }
    }

    fun download(assets: List<Asset>) {
        val skippedFolders = assets.count { it.isFolder }
        val files = assets.filterNot { it.isFolder }
        clearSelection()
        if (files.isEmpty()) {
            if (skippedFolders > 0) _messages.tryEmit(str(R.string.browser_bulk_no_files))
            return
        }
        viewModelScope.launch {
            var started = 0
            var failed = 0
            var lastError: String? = null
            files.forEach { asset ->
                dev.finalish.core.util.runCatchingCancellable {
                    val target = dev.finalish.core.transfer.resolveDownloadAsset(getApplication(), repo, account, asset)
                    val fresh = repo.fileNow(account, target.id)
                    if (fresh.mediaLinks?.original?.downloadUrl == null) error(str(R.string.viewer_msg_downloads_disabled))
                    transferManager.download(account, fresh)
                }.onSuccess { started++ }
                    .onFailure { failed++; lastError = it.message ?: it.userMessage() }
            }
            val msg = buildList {
                if (started > 0) add(plural(R.plurals.browser_msg_saving_offline, started))
                if (failed > 0) {
                    add(if (started == 0 && failed == 1 && lastError != null) lastError else plural(R.plurals.browser_msg_failed_items, failed))
                }
                if (skippedFolders > 0) add(plural(R.plurals.browser_msg_folders_skipped, skippedFolders))
            }.joinToString(" · ")
            if (msg.isNotEmpty()) _messages.emit(msg)
        }
    }

    /** "Download": the original into Download/Finalish, as in the viewer's menu. */
    fun saveToDevice(asset: Asset) {
        viewModelScope.launch {
            dev.finalish.core.util.runCatchingCancellable { dev.finalish.core.transfer.saveToDevice(getApplication(), repo, account, asset) }
                .onSuccess { _messages.emit(res.getString(R.string.viewer_msg_downloading, asset.media.name.ifBlank { asset.name })) }
                .onFailure { _messages.emit(it.message ?: it.userMessage()) }
        }
    }

    private val _folderDownload = MutableStateFlow<FolderDownloadUi?>(null)
    /** "Download" on a folder: walking it, then waiting for the confirmation. */
    val folderDownload = _folderDownload.asStateFlow()
    private var folderScan: Job? = null

    fun downloadFolder(folder: Asset) {
        folderScan?.cancel()
        _folderDownload.value = FolderDownloadUi.Scanning(folder.name)
        folderScan = viewModelScope.launch {
            dev.finalish.core.util.runCatchingCancellable {
                dev.finalish.core.transfer.scanFolder(repo, account, folder) { n ->
                    _folderDownload.update { (it as? FolderDownloadUi.Scanning)?.copy(found = n) ?: it }
                }
            }.onSuccess { tree ->
                val ready = FolderDownloadUi.Ready(folder.name, tree)
                if (ready.summary.files == 0) {
                    _folderDownload.value = null
                    _messages.emit(res.getString(R.string.browser_folder_download_empty, folder.name))
                } else {
                    _folderDownload.value = ready
                }
            }.onFailure {
                _folderDownload.value = null
                _messages.emit(it.userMessage())
            }
        }
    }

    fun setFolderDownloadAllVersions(all: Boolean) =
        _folderDownload.update { (it as? FolderDownloadUi.Ready)?.copy(allVersions = all) ?: it }

    fun cancelFolderDownload() {
        folderScan?.cancel()
        _folderDownload.value = null
    }

    fun confirmFolderDownload() {
        val ready = _folderDownload.value as? FolderDownloadUi.Ready ?: return
        _folderDownload.value = null
        val items = dev.finalish.core.transfer.FolderDownloadPlan.plan(ready.tree, ready.allVersions)
        transferManager.downloadFolder(account, ready.folderName, items)
        _messages.tryEmit(plural(R.plurals.browser_folder_download_started, items.size))
    }

    private val _folderUpload = MutableStateFlow<FolderUploadUi?>(null)
    /** "Upload folder": reading the picked folder, then waiting for the confirmation. */
    val folderUpload = _folderUpload.asStateFlow()
    private var localScan: Job? = null

    fun pickUploadFolder(treeUri: Uri) {
        if (!transferManager.holdFolder(treeUri)) {
            _messages.tryEmit(str(R.string.core_transfer_read_failed))
            return
        }
        localScan?.cancel()
        _folderUpload.value = FolderUploadUi.Scanning(treeUri)
        localScan = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            dev.finalish.core.util.runCatchingCancellable {
                dev.finalish.core.transfer.scanLocalFolder(getApplication(), treeUri) { n ->
                    _folderUpload.update { (it as? FolderUploadUi.Scanning)?.copy(found = n) ?: it }
                }
            }.mapCatching { root ->
                // A folder with that name already there: offer to merge with it (or a new name).
                val siblings = repo.childrenNow(account, folderId).filter { it.isFolder }
                val same = siblings.firstOrNull { it.name == root.name }
                    ?: return@mapCatching FolderUploadUi.Ready(treeUri, root)
                val tree = dev.finalish.core.transfer.scanFolder(repo, account, same) {}
                FolderUploadUi.Ready(
                    treeUri, root, existing = tree,
                    newName = dev.finalish.core.transfer.FolderUploadPlan.freeName(root.name, siblings.map { it.name }.toSet()),
                )
            }.onSuccess { ready ->
                val root = ready.root
                if (FolderUploadPlan.summary(root).files == 0) {
                    _folderUpload.value = null
                    transferManager.releaseFolder(treeUri)
                    _messages.emit(res.getString(R.string.browser_folder_upload_empty, root.name))
                } else {
                    _folderUpload.value = ready
                }
            }.onFailure {
                _folderUpload.value = null
                transferManager.releaseFolder(treeUri)
                _messages.emit(it.userMessage())
            }
        }
    }

    fun setFolderUploadMerge(merge: Boolean) =
        _folderUpload.update { (it as? FolderUploadUi.Ready)?.copy(merge = merge) ?: it }

    fun setFolderUploadFiles(files: dev.finalish.core.transfer.ExistingFiles) =
        _folderUpload.update { (it as? FolderUploadUi.Ready)?.copy(files = files) ?: it }

    fun cancelFolderUpload() {
        localScan?.cancel()
        _folderUpload.value?.let { transferManager.releaseFolder(it.treeUri) }
        _folderUpload.value = null
    }

    fun confirmFolderUpload() {
        val ready = _folderUpload.value as? FolderUploadUi.Ready ?: return
        _folderUpload.value = null
        // Nothing left to send (all already there): no job, and the grant goes back.
        if (ready.summary.files == 0) {
            transferManager.releaseFolder(ready.treeUri)
            _messages.tryEmit(res.getString(R.string.browser_folder_upload_nothing_new, ready.root.name))
            return
        }
        transferManager.uploadFolder(account, folderId, ready.treeUri, ready.plan)
        _messages.tryEmit(plural(R.plurals.browser_uploading_files, ready.summary.files))
    }

    fun upload(uris: List<Uri>, folderName: String) {
        if (uris.isEmpty()) return
        transferManager.upload(account, folderId, folderName, uris)
        _messages.tryEmit(plural(R.plurals.browser_uploading_files, uris.size))
    }

    /** Runs a change, reports it, then reloads the folder (and its flattened files) from the server. */
    private fun op(success: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            _messages.report({ success }) { block() }
            clearSelection()
            repo.invalidateFolder(account, folderId)
            refresh(force = true)
            if (settings.value.flattenFolders) loadFlat()
        }
    }

    companion object {
        private val USER_FIELD_TYPES = setOf("user_single", "user_multi", "users")
        /** Fields whose value is a list: an empty list clears them for every file in one call. */
        private val LIST_FIELD_TYPES = setOf("select", "select_multi") + USER_FIELD_TYPES

        val Factory = viewModelFactory {
            initializer {
                val c = container
                FolderViewModel(application, createSavedStateHandle(), c.repository, c.settings, c.transfers, c.transferManager)
            }
        }
    }
}

/** Quick type chips above the folder content. */
enum class KindFilter(@StringRes val labelRes: Int) {
    All(R.string.browser_kind_all), Video(R.string.browser_kind_video), Images(R.string.browser_kind_images),
    Audio(R.string.browser_kind_audio), Documents(R.string.browser_kind_docs), Review(R.string.browser_kind_review);

    fun matches(a: Asset): Boolean = when (this) {
        All -> true
        Video -> a.kind == dev.finalish.core.model.MediaKind.Video
        Images -> a.kind == dev.finalish.core.model.MediaKind.Image
        Audio -> a.kind == dev.finalish.core.model.MediaKind.Audio
        Documents -> a.kind == dev.finalish.core.model.MediaKind.Pdf || a.kind == dev.finalish.core.model.MediaKind.Other
        Review -> dev.finalish.core.util.SearchText.normalize(a.statusField?.textValue.orEmpty()).let { norm ->
            REVIEW_STEMS.any { it in norm }
        }
    }

    companion object {
        // Covers English, Italian, German, Spanish, French and Portuguese review/approval statuses
        // after diacritic stripping (e.g. prüfung -> prufung, revisión/révision/revisão -> revision/revisao).
        private val REVIEW_STEMS = listOf("review", "await", "pending", "revis", "approv", "attesa", "pruf", "aguard")
    }
}

/** Derived flows keep running this long after the screen stops watching (rotation, a quick back-and-forth). */
private const val STOP_TIMEOUT_MS = 5_000L

/** Background refreshes keep the cards' signed links this long before taking the server's newer ones. */
private const val LINKS_MAX_AGE_MS = 30 * 60_000L

private fun String.unsigned(): String = substringBefore('?')
private fun dev.finalish.core.model.MediaLink.unsigned() =
    copy(url = url?.unsigned(), downloadUrl = downloadUrl?.unsigned(), inlineUrl = inlineUrl?.unsigned())

/** The asset with the rotating part of its signed links (the query string) dropped, for comparisons. */
private fun Asset.unsigned(): Asset = copy(
    mediaLinks = mediaLinks?.let { l ->
        l.copy(
            original = l.original?.unsigned(), thumbnail = l.thumbnail?.unsigned(), thumbnailHq = l.thumbnailHq?.unsigned(),
            video180 = l.video180?.unsigned(), highQuality = l.highQuality?.unsigned(), efficient = l.efficient?.unsigned(),
            scrubSheet = l.scrubSheet?.unsigned(),
        )
    },
    creator = creator?.let { it.copy(avatarUrl = it.avatarUrl?.unsigned()) },
    headVersion = headVersion?.unsigned(),
)
