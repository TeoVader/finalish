package dev.finalish.ui.search

import android.app.Application
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected as selectedSemantic
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.finalish.R
import dev.finalish.core.data.FrameioRepository
import dev.finalish.core.data.SearchResult
import dev.finalish.core.data.SettingsStore
import dev.finalish.core.model.Asset
import dev.finalish.core.model.MediaKind
import dev.finalish.core.model.Project
import dev.finalish.core.network.userMessage
import dev.finalish.core.util.Format
import dev.finalish.ui.application
import dev.finalish.ui.browser.AssetThumbnail
import dev.finalish.ui.components.EmptyState
import dev.finalish.ui.components.StatusPill
import dev.finalish.ui.components.pressable
import dev.finalish.ui.components.shimmer
import dev.finalish.ui.container
import dev.finalish.ui.home.projectGradient
import dev.finalish.ui.theme.Palette
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

data class SearchUi(
    val query: String = "",
    val smart: Boolean = false,
    val loading: Boolean = false,
    val results: List<SearchResult>? = null,
    val error: String? = null,
    val recent: List<String> = emptyList(),
    val filter: SearchFilter = SearchFilter.All,
    val mediaKind: MediaKind? = null,
    val projectId: String? = null,
    val next: String? = null,
    val loadingMore: Boolean = false,
    val pageSeq: Int = 0,
    val loadMoreError: Boolean = false,
    val autoLoadPages: Int = 0,
) {
    val hasClientFilter: Boolean get() = mediaKind != null || projectId != null
    val autoLoadCapped: Boolean get() = hasClientFilter && autoLoadPages >= MAX_AUTO_FILTER_PAGES

    /** Results narrowed by the client-side media kind and project filters. */
    val filteredResults: List<SearchResult>?
        get() = results?.filter { r ->
            val kindOk = mediaKind == null || (r is SearchResult.AssetHit && !r.asset.isFolder && r.asset.kind == mediaKind)
            val projectOk = projectId == null || when (r) {
                is SearchResult.AssetHit -> r.asset.projectId == projectId
                is SearchResult.ProjectHit -> r.project.id == projectId
            }
            kindOk && projectOk
        }
}

enum class SearchFilter(@StringRes val labelRes: Int) {
    All(R.string.search_filter_all),
    Files(R.string.search_filter_files),
    Folders(R.string.search_filter_folders),
    Projects(R.string.search_filter_projects),
}

val SEARCH_MEDIA_KINDS = listOf(MediaKind.Video, MediaKind.Image, MediaKind.Audio, MediaKind.Pdf)

sealed interface SearchEvent {
    /** The selected account; a query restored after process death runs once it is known. */
    data class SetAccount(val accountId: String) : SearchEvent
    data class SetQuery(val query: String) : SearchEvent
    data object ToggleSmart : SearchEvent
    data class SetFilter(val filter: SearchFilter) : SearchEvent
    data class SetMediaKind(val kind: MediaKind?) : SearchEvent
    data class SetProject(val projectId: String?) : SearchEvent
    /** Keyboard Search: remember the query and run it immediately. */
    data object Submit : SearchEvent
    /** Opening a result: remember the query in recent history without resetting pagination. */
    data class RememberRecent(val query: String) : SearchEvent
    data class RemoveRecent(val query: String) : SearchEvent
    data object LoadMore : SearchEvent
    data object AutoLoadMore : SearchEvent
}

private data class SearchRequest(
    val account: String = "",
    val query: String = "",
    val smart: Boolean = false,
    val filter: SearchFilter = SearchFilter.All,
    val immediate: Boolean = false,
    val nonce: Int = 0,
)

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class SearchViewModel(
    app: Application,
    private val saved: androidx.lifecycle.SavedStateHandle,
    private val repo: FrameioRepository,
    private val settingsStore: SettingsStore,
) : AndroidViewModel(app) {

    // Query, Smart search and filters survive the app being killed in the background.
    private val _ui = MutableStateFlow(
        SearchUi(
            query = saved.get<String>("query").orEmpty(),
            smart = saved.get<Boolean>("smart") ?: false,
            filter = saved.get<String>("filter")?.let { n -> SearchFilter.entries.find { it.name == n } } ?: SearchFilter.All,
            mediaKind = saved.get<String>("mediaKind")?.let { n -> MediaKind.entries.find { it.name == n } },
            projectId = saved.get<String>("projectId")?.takeIf { it.isNotBlank() },
            recent = settingsStore.settings.value.recentSearches,
        ),
    )
    val ui: StateFlow<SearchUi> = _ui.asStateFlow()
    private val requests = MutableStateFlow(SearchRequest())
    private var account: String = ""
    private var requestNonce = 0

    fun onEvent(e: SearchEvent) {
        when (e) {
            is SearchEvent.SetAccount -> setAccount(e.accountId)
            is SearchEvent.SetQuery -> setQuery(e.query)
            SearchEvent.ToggleSmart -> toggleSmart()
            is SearchEvent.SetFilter -> setFilter(e.filter)
            is SearchEvent.SetMediaKind -> setMediaKind(e.kind)
            is SearchEvent.SetProject -> setProject(e.projectId)
            SearchEvent.Submit -> submit()
            is SearchEvent.RememberRecent -> rememberRecent(e.query)
            is SearchEvent.RemoveRecent -> removeRecent(e.query)
            SearchEvent.LoadMore -> loadMore(auto = false)
            SearchEvent.AutoLoadMore -> loadMore(auto = true)
        }
    }

    private fun setAccount(value: String) {
        if (account == value) return
        account = value
        moreJob?.cancel()
        _ui.update {
            it.copy(
                results = null,
                projectId = null,
                next = null,
                error = null,
                loading = false,
                loadingMore = false,
                loadMoreError = false,
                autoLoadPages = 0,
                pageSeq = it.pageSeq + 1,
            )
        }
        emitRequest(immediate = true)
    }

    init {
        viewModelScope.launch {
            _ui.collect {
                saved["query"] = it.query
                saved["smart"] = it.smart
                saved["filter"] = it.filter.name
                saved["mediaKind"] = it.mediaKind?.name
                saved["projectId"] = it.projectId
            }
        }
        viewModelScope.launch {
            settingsStore.settings.map { it.recentSearches }.distinctUntilChanged().collect { persisted ->
                if (pendingRecentOps == 0) _ui.update { it.copy(recent = persisted) }
            }
        }
        viewModelScope.launch {
            requests
                .debounce { if (it.immediate) 0L else DEBOUNCE_MS }
                .flatMapLatest { req ->
                    moreJob?.cancel()
                    val q = req.query.trim()
                    if (q.length < 2 || req.account.isBlank()) {
                        flowOf<SearchOutcome>(SearchOutcome.Cleared)
                    } else {
                        flow<SearchOutcome> {
                            emit(SearchOutcome.Loading)
                            val f = req.filter
                            val result = dev.finalish.core.util.runCatchingCancellable {
                                repo.searchPage(
                                    account = req.account,
                                    query = q,
                                    semantic = req.smart,
                                    after = null,
                                    files = f == SearchFilter.All || f == SearchFilter.Files,
                                    folders = f == SearchFilter.All || f == SearchFilter.Folders,
                                    projects = f == SearchFilter.All || f == SearchFilter.Projects,
                                )
                            }
                            emit(
                                result.fold(
                                    onSuccess = { (items, next) -> SearchOutcome.Ready(items, next) },
                                    onFailure = { e -> SearchOutcome.Error(e.userMessage()) },
                                ),
                            )
                        }
                    }
                }
                .collect { outcome ->
                    when (outcome) {
                        SearchOutcome.Cleared -> _ui.update {
                            it.copy(results = null, next = null, loading = false, loadingMore = false, loadMoreError = false, autoLoadPages = 0, error = null)
                        }
                        SearchOutcome.Loading -> _ui.update {
                            it.copy(loading = true, error = null, next = null, loadingMore = false, loadMoreError = false, autoLoadPages = 0)
                        }
                        is SearchOutcome.Ready -> _ui.update {
                            it.copy(results = outcome.results, next = outcome.next, loading = false, error = null, autoLoadPages = 0, pageSeq = it.pageSeq + 1)
                        }
                        is SearchOutcome.Error -> _ui.update {
                            it.copy(error = outcome.message, loading = false)
                        }
                    }
                }
        }
    }

    private sealed interface SearchOutcome {
        data object Cleared : SearchOutcome
        data object Loading : SearchOutcome
        data class Ready(val results: List<SearchResult>, val next: String?) : SearchOutcome
        data class Error(val message: String) : SearchOutcome
    }

    private fun emitRequest(immediate: Boolean) {
        val u = _ui.value
        val q = u.query.trim()
        moreJob?.cancel()
        if (q.length < 2 || account.isBlank()) {
            _ui.update { it.copy(results = null, next = null, loading = false, loadingMore = false, loadMoreError = false, autoLoadPages = 0, error = null) }
        } else {
            // Drop any cursor from the previous query immediately so scrolling during the debounce
            // window can never paginate the old query's cursor under the new query text.
            _ui.update { it.copy(next = null, loadingMore = false, loadMoreError = false, autoLoadPages = 0) }
        }
        requests.value = SearchRequest(
            account = account,
            query = u.query,
            smart = u.smart,
            filter = u.filter,
            immediate = immediate,
            nonce = ++requestNonce,
        )
    }

    private fun setQuery(q: String) {
        _ui.update { it.copy(query = q) }
        emitRequest(immediate = false)
    }

    private fun toggleSmart() {
        _ui.update { it.copy(smart = !it.smart) }
        emitRequest(immediate = true)
    }

    private fun setFilter(f: SearchFilter) {
        // Switching to Folders or Projects makes a file-only media kind filter meaningless; clear it.
        val keepKind = f == SearchFilter.All || f == SearchFilter.Files
        _ui.update { it.copy(filter = f, mediaKind = if (keepKind) it.mediaKind else null) }
        emitRequest(immediate = true)
    }

    private fun setMediaKind(kind: MediaKind?) {
        _ui.update { s ->
            val nextKind = if (s.mediaKind == kind) null else kind
            val nextFilter = if (nextKind != null && (s.filter == SearchFilter.Folders || s.filter == SearchFilter.Projects)) {
                SearchFilter.Files
            } else s.filter
            s.copy(mediaKind = nextKind, filter = nextFilter, autoLoadPages = 0)
        }
        // Only re-query server if scope switched from Folders/Projects to Files.
        if (_ui.value.filter != requests.value.filter && _ui.value.query.trim().length >= 2) {
            emitRequest(immediate = true)
        }
    }

    private fun setProject(projectId: String?) {
        _ui.update { it.copy(projectId = if (it.projectId == projectId) null else projectId, autoLoadPages = 0) }
    }

    private fun page(after: String?) = _ui.value.filter.let { f ->
        val q = _ui.value.query.trim()
        suspend {
            repo.searchPage(
                account, q, _ui.value.smart, after,
                f == SearchFilter.All || f == SearchFilter.Files,
                f == SearchFilter.All || f == SearchFilter.Folders,
                f == SearchFilter.All || f == SearchFilter.Projects,
            )
        }
    }

    private fun loadMore(auto: Boolean) {
        val ui = _ui.value
        val after = ui.next ?: return
        if (ui.loadingMore) return
        if (auto && ui.autoLoadCapped) return
        _ui.update {
            it.copy(
                loadingMore = true,
                loadMoreError = false,
                autoLoadPages = if (auto && it.hasClientFilter) it.autoLoadPages + 1 else 0,
            )
        }
        moreJob = viewModelScope.launch {
            runCatching { page(after)() }
                .onSuccess { (r, next) ->
                    // Results already listed are not repeated (the list keys by id).
                    _ui.update {
                        it.copy(
                            results = (it.results.orEmpty() + r).distinctBy(::resultKey),
                            next = next,
                            loadingMore = false,
                            loadMoreError = false,
                            pageSeq = it.pageSeq + 1,
                        )
                    }
                }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    _ui.update { s -> s.copy(loadingMore = false, loadMoreError = true) }
                }
        }
    }

    /** The next page of the current query; a new query cancels it, so old results never join the new ones. */
    private var moreJob: Job? = null
    private val recentMutex = Mutex()
    private var pendingRecentOps = 0

    private fun updateRecent(transform: (List<String>) -> List<String>) {
        pendingRecentOps++
        _ui.update { it.copy(recent = transform(it.recent)) }
        viewModelScope.launch {
            try {
                recentMutex.withLock {
                    settingsStore.updateNow { it.copy(recentSearches = transform(it.recentSearches)) }
                }
            } finally {
                pendingRecentOps--
            }
        }
    }

    private fun rememberRecent(raw: String) {
        val q = raw.trim()
        if (q.isBlank()) return
        updateRecent { list -> (listOf(q) + list.filterNot { it == q }).take(MAX_RECENT_SEARCHES) }
    }

    private fun removeRecent(query: String) {
        updateRecent { list -> list.filterNot { it == query } }
    }

    private fun submit() {
        rememberRecent(_ui.value.query)
        emitRequest(immediate = true)
    }

    companion object {
        private const val DEBOUNCE_MS = 350L
        private const val MAX_RECENT_SEARCHES = 10
        val Factory = viewModelFactory {
            initializer { SearchViewModel(application, createSavedStateHandle(), container.repository, container.settings) }
        }
    }
}

@Composable
fun SearchTab(
    accountId: String?,
    onOpenAsset: (Asset) -> Unit,
    onOpenProject: (Project) -> Unit,
    contentPadding: PaddingValues,
    vm: SearchViewModel = viewModel(factory = SearchViewModel.Factory),
) {
    LaunchedEffect(accountId) { vm.onEvent(SearchEvent.SetAccount(accountId.orEmpty())) }
    val ui by vm.ui.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val container = remember { dev.finalish.FinalishApp.container(context) }
    val opened = remember(accountId, ui.results == null) { accountId?.let { container.activityWatch.recentlyOpened(it) }.orEmpty() }
    // Project names for "Recently opened", result subtitles and the project filter picker.
    val projectNames = remember(accountId) { androidx.compose.runtime.mutableStateMapOf<String, String>() }
    val wanted = remember(opened, ui.results, ui.projectId) {
        (
            opened.map { it.projectId } +
                ui.results.orEmpty().mapNotNull {
                    when (it) {
                        is SearchResult.AssetHit -> it.asset.projectId
                        is SearchResult.ProjectHit -> it.project.id
                    }
                } +
                listOfNotNull(ui.projectId)
            ).filter { it.isNotBlank() }.distinct()
    }
    LaunchedEffect(wanted, ui.results, accountId) {
        val acc = accountId ?: return@LaunchedEffect
        val cached = container.repository.cachedProjectNames(acc)
        if (cached.isNotEmpty()) projectNames.putAll(cached)
        ui.results.orEmpty().forEach { r ->
            if (r is SearchResult.ProjectHit && r.project.id.isNotBlank() && r.project.name.isNotBlank()) {
                projectNames[r.project.id] = r.project.name
            }
        }
        val missing = wanted.filterNot { it in projectNames }.take(20)
        if (missing.isEmpty()) return@LaunchedEffect
        val gate = Semaphore(4)
        coroutineScope {
            missing.map { id ->
                async {
                    gate.withPermit {
                        dev.finalish.core.util.runCatchingCancellable { id to container.repository.project(acc, id).name }.getOrNull()
                    }
                }
            }.awaitAll().filterNotNull().forEach { (id, name) -> projectNames[id] = name }
        }
    }
    var projectMenu by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Text(stringResource(R.string.search_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 14.dp))
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Palette.Surface2)
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Search, null, tint = Palette.TextTertiary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f)) {
                    if (ui.query.isEmpty()) {
                        Text(
                            stringResource(if (ui.smart) R.string.search_hint_smart else R.string.search_hint),
                            color = Palette.TextTertiary,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    BasicTextField(
                        value = ui.query,
                        onValueChange = { vm.onEvent(SearchEvent.SetQuery(it)) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Palette.Text),
                        cursorBrush = SolidColor(Palette.Accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { vm.onEvent(SearchEvent.Submit) }),
                        modifier = Modifier.fillMaxWidth().testTag("search_input"),
                    )
                }
                if (ui.query.isNotEmpty()) {
                    Icon(Icons.Rounded.Close, stringResource(R.string.search_clear), tint = Palette.TextTertiary, modifier = Modifier.size(20.dp).pressable({ vm.onEvent(SearchEvent.SetQuery("")) }))
                }
            }
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (ui.smart) Palette.AccentContainer else Palette.Surface2)
                    .border(1.dp, if (ui.smart) Palette.Accent else Palette.Hairline, RoundedCornerShape(14.dp))
                    .semantics {
                        selectedSemantic = ui.smart
                        toggleableState = ToggleableState(ui.smart)
                    }
                    .pressable({ vm.onEvent(SearchEvent.ToggleSmart) }, scaleTo = 0.9f),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.AutoAwesome, stringResource(R.string.search_smart), tint = if (ui.smart) Palette.AccentBright else Palette.TextSecondary)
            }
        }
        if (ui.smart) {
            Text(
                stringResource(R.string.search_smart_hint),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.AccentBright,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 10.dp),
        ) {
            items(SearchFilter.entries, key = { it.name }) { f ->
                dev.finalish.ui.home.Chip(stringResource(f.labelRes), ui.filter == f) { vm.onEvent(SearchEvent.SetFilter(f)) }
            }
        }
        if (ui.filter == SearchFilter.All || ui.filter == SearchFilter.Files || projectNames.isNotEmpty() || ui.projectId != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (projectNames.isNotEmpty() || ui.projectId != null) {
                    Box {
                        val selectedName = ui.projectId?.let { projectNames[it] ?: stringResource(R.string.search_project) }
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(if (ui.projectId != null) Palette.AccentContainer else Palette.Surface2)
                                .border(1.dp, if (ui.projectId != null) Palette.Accent else Palette.Hairline, RoundedCornerShape(50))
                                .pressable({ projectMenu = true }, scaleTo = 0.94f)
                                .padding(start = 12.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Folder, null, tint = if (ui.projectId != null) Palette.AccentBright else Palette.TextSecondary, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                selectedName ?: stringResource(R.string.search_all_projects),
                                style = MaterialTheme.typography.labelLarge,
                                color = if (ui.projectId != null) Palette.AccentBright else Palette.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Icon(Icons.Rounded.KeyboardArrowDown, null, tint = if (ui.projectId != null) Palette.AccentBright else Palette.TextTertiary, modifier = Modifier.size(16.dp))
                        }
                        DropdownMenu(projectMenu, onDismissRequest = { projectMenu = false }, shape = dev.finalish.ui.theme.MenuShape) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.search_all_projects)) },
                                onClick = { projectMenu = false; vm.onEvent(SearchEvent.SetProject(null)) },
                            )
                            projectNames.entries.sortedBy { it.value.lowercase() }.forEach { (id, name) ->
                                DropdownMenuItem(
                                    text = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    onClick = { projectMenu = false; vm.onEvent(SearchEvent.SetProject(id)) },
                                )
                            }
                        }
                    }
                }
                if (ui.filter == SearchFilter.All || ui.filter == SearchFilter.Files) {
                    SEARCH_MEDIA_KINDS.forEach { mk ->
                        dev.finalish.ui.home.Chip(stringResource(kindLabel(mk)), ui.mediaKind == mk) {
                            vm.onEvent(SearchEvent.SetMediaKind(mk))
                        }
                    }
                }
            }
        }

        AnimatedContent(
            targetState = when {
                ui.loading && ui.results == null -> 0
                ui.results == null -> 1
                else -> 2
            },
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "search",
        ) { mode ->
            LazyColumn(
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = contentPadding.calculateBottomPadding() + 16.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                when (mode) {
                    0 -> items(6, key = { "sk$it" }, contentType = { "skeleton" }) { ResultSkeleton() }
                    1 -> {
                        if (ui.error != null) item(key = "error", contentType = "empty") { EmptyState(Icons.Rounded.SearchOff, stringResource(R.string.search_failed), ui.error) }
                        else if (opened.isNotEmpty() || ui.recent.isNotEmpty()) {
                            if (opened.isNotEmpty()) {
                                item(key = "opened-header", contentType = "header") {
                                    Text(stringResource(R.string.search_recently_opened), style = MaterialTheme.typography.labelSmall, color = Palette.TextTertiary, modifier = Modifier.padding(8.dp))
                                }
                                items(opened, key = { "o" + it.fileId }, contentType = { "opened" }) { w ->
                                    val kind = MediaKind.of(null, w.name)
                                    val base = remember(w.fileId, w.name, w.projectId) {
                                        Asset(id = w.fileId, name = w.name, projectId = w.projectId)
                                    }
                                    val thumb by androidx.compose.runtime.produceState<Asset?>(null, w.fileId) {
                                        value = container.repository.withThumbnail(w.accountId, base)
                                    }
                                    Row(
                                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                            .pressable({ onOpenAsset(thumb ?: base) }, scaleTo = 0.98f)
                                            .padding(10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(Modifier.size(width = 56.dp, height = 40.dp).clip(RoundedCornerShape(10.dp)).background(Palette.Surface2)) {
                                            thumb?.takeIf { it.thumbnailUrl != null }?.let { AssetThumbnail(it, Modifier.fillMaxSize(), scrubbable = false) }
                                                ?: dev.finalish.ui.components.KindPlaceholder(kind, Modifier.fillMaxSize())
                                        }
                                        Spacer(Modifier.width(12.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(w.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                listOfNotNull(projectNames[w.projectId], Format.relative(java.time.Instant.ofEpochMilli(w.touchedAt).toString())).joinToString(" · "),
                                                style = MaterialTheme.typography.bodySmall, color = Palette.TextTertiary, maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                            if (ui.recent.isNotEmpty()) {
                                item(key = "recent-header", contentType = "header") { Text(stringResource(R.string.search_recent_searches), style = MaterialTheme.typography.labelSmall, color = Palette.TextTertiary, modifier = Modifier.padding(8.dp)) }
                                items(ui.recent, key = { "recent:$it" }, contentType = { "recent" }) { r ->
                                    Row(
                                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).pressable({ vm.onEvent(SearchEvent.SetQuery(r)) }, scaleTo = 0.98f)
                                            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(Icons.Rounded.History, null, tint = Palette.TextTertiary, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(12.dp))
                                        Text(r, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                        Icon(
                                            Icons.Rounded.Close,
                                            stringResource(R.string.search_remove_recent),
                                            tint = Palette.TextTertiary,
                                            modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp))
                                                .pressable({ vm.onEvent(SearchEvent.RemoveRecent(r)) }, scaleTo = 0.85f)
                                                .padding(7.dp),
                                        )
                                    }
                                }
                            }
                        } else item(key = "empty", contentType = "empty") {
                            EmptyState(Icons.Rounded.Search, stringResource(R.string.search_everything), stringResource(R.string.search_everything_message))
                        }
                    }
                    else -> {
                        val results = ui.filteredResults.orEmpty()
                        if (results.isEmpty() && ui.next == null) {
                            item(key = "no-results", contentType = "empty") {
                                EmptyState(Icons.Rounded.SearchOff, stringResource(R.string.search_no_results), stringResource(if (!ui.smart) R.string.search_try_different_smart else R.string.search_try_different))
                            }
                        }
                        items(results, key = ::resultKey, contentType = { if (it is SearchResult.AssetHit) "asset" else "project" }) { r ->
                            when (r) {
                                is SearchResult.AssetHit -> AssetResult(r.asset, projectNames[r.asset.projectId], accountId) { enriched ->
                                    vm.onEvent(SearchEvent.RememberRecent(ui.query))
                                    onOpenAsset(enriched)
                                }
                                is SearchResult.ProjectHit -> ProjectResult(r.project) {
                                    vm.onEvent(SearchEvent.RememberRecent(ui.query))
                                    onOpenProject(r.project)
                                }
                            }
                        }
                        if (ui.next != null) item(key = "more", contentType = "more") {
                            if (ui.loadMoreError) {
                                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        stringResource(R.string.common_try_again),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = Palette.AccentBright,
                                        modifier = Modifier.clip(RoundedCornerShape(10.dp))
                                            .pressable({ vm.onEvent(SearchEvent.LoadMore) })
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                    )
                                }
                            } else if (ui.autoLoadCapped) {
                                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        stringResource(R.string.search_load_more),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = Palette.AccentBright,
                                        modifier = Modifier.clip(RoundedCornerShape(10.dp))
                                            .pressable({ vm.onEvent(SearchEvent.LoadMore) })
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                    )
                                }
                            } else {
                                LaunchedEffect(results.size, ui.next, ui.pageSeq) { vm.onEvent(SearchEvent.AutoLoadMore) }
                                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                    androidx.compose.material3.CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AssetResult(hit: Asset, projectName: String?, accountId: String?, onClick: (Asset) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    // Search hits have no media links; the thumbnail arrives a moment later.
    val asset by androidx.compose.runtime.produceState(hit, hit.id, hit.updatedAt) {
        if (accountId != null) dev.finalish.FinalishApp.container(context).repository.withThumbnail(accountId, hit)?.let { value = it }
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).pressable({ onClick(asset) }, scaleTo = 0.98f).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(88.dp).aspectRatio(16f / 10f).clip(RoundedCornerShape(10.dp)).background(Palette.Surface2)) {
            AssetThumbnail(asset, Modifier.fillMaxSize(), scrubbable = false)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(asset.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusPill(asset.statusField?.textValue, compact = true)
                Text(
                    listOfNotNull(
                        projectName ?: when { asset.isFolder -> stringResource(R.string.search_folder); asset.isVersionStack -> stringResource(R.string.search_version_stack); else -> stringResource(kindLabel(asset.kind)) },
                        Format.relative(asset.updatedAt).ifBlank { null },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = Palette.TextTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ProjectResult(project: Project, onClick: () -> Unit) {
    val gradient = remember(project.id) { projectGradient(project.id) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).pressable(onClick, scaleTo = 0.98f).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.width(88.dp).aspectRatio(16f / 10f).clip(RoundedCornerShape(10.dp)).background(gradient),
            contentAlignment = Alignment.Center,
        ) {
            Text(Format.initials(project.name), style = MaterialTheme.typography.titleMedium)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(project.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(stringResource(R.string.search_project), style = MaterialTheme.typography.bodySmall, color = Palette.TextTertiary)
        }
    }
}

@Composable
private fun ResultSkeleton() {
    Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(88.dp).aspectRatio(16f / 10f).shimmer())
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Box(Modifier.fillMaxWidth(0.7f).height(12.dp).shimmer())
            Spacer(Modifier.height(8.dp))
            Box(Modifier.fillMaxWidth(0.4f).height(10.dp).shimmer())
        }
    }
}

/** The file type shown when a hit has no project name (same words as the enum's names). */
@StringRes
private fun kindLabel(kind: MediaKind): Int = when (kind) {
    MediaKind.Folder -> R.string.search_folder
    MediaKind.Video -> R.string.search_kind_video
    MediaKind.Image -> R.string.search_kind_image
    MediaKind.Audio -> R.string.search_kind_audio
    MediaKind.Pdf -> R.string.search_kind_pdf
    MediaKind.Other -> R.string.search_kind_other
}

private const val MAX_AUTO_FILTER_PAGES = 3

private fun resultKey(r: SearchResult): String = when (r) {
    is SearchResult.AssetHit -> r.asset.id
    is SearchResult.ProjectHit -> "p" + r.project.id
}
