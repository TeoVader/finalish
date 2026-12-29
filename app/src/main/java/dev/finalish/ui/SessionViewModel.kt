package dev.finalish.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.finalish.AppContainer
import dev.finalish.core.auth.AuthState
import dev.finalish.core.model.Account
import dev.finalish.core.model.User
import dev.finalish.core.network.userMessage
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SessionState(
    val me: User? = null,
    val accounts: List<Account> = emptyList(),
    val accountId: String? = null,
    val error: String? = null,
) {
    val account: Account? get() = accounts.firstOrNull { it.id == accountId }
}

/** Activity-scoped session: current user, accounts and selected account. */
class SessionViewModel(app: Application, val container: AppContainer) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(SessionState(accountId = container.settings.settings.value.accountId))
    val state: StateFlow<SessionState> = _state.asStateFlow()

    /** Files shared into the app, waiting for a destination folder. */
    private val _incomingUploads = MutableStateFlow<List<Uri>>(emptyList())
    val incomingUploads: StateFlow<List<Uri>> = _incomingUploads.asStateFlow()

    /** Frame.io web link to open once signed in (project id to asset id). */
    private val _deepLink = MutableStateFlow<String?>(null)
    val deepLink: StateFlow<String?> = _deepLink.asStateFlow()

    /** A Home tab to switch to on arrival (e.g. Transfers, from a folder's upload strip). */
    private val _homeTab = MutableStateFlow<Int?>(null)
    val homeTab: StateFlow<Int?> = _homeTab.asStateFlow()
    fun showHomeTab(index: Int) { _homeTab.value = index }
    fun consumeHomeTab() { _homeTab.value = null }

    init {
        viewModelScope.launch {
            container.auth.state.collectLatest { s ->
                if (s is AuthState.SignedIn) load() else {
                    // A load still running would fill the account back in after sign-out.
                    loadJob?.cancel()
                    _state.value = SessionState()
                    _incomingUploads.value = emptyList()
                    incomingSource = null
                    _deepLink.value = null
                }
            }
        }
    }

    private var loadJob: kotlinx.coroutines.Job? = null

    fun load() {
        _state.update { it.copy(error = null) }
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            runCatching {
                // Hydrate immediately from persisted settings and JsonCache so Home can paint
                // cached projects on the first frame without waiting on the network.
                val (saved, cachedMe, cachedAccounts) = coroutineScope {
                    val savedJob = async { container.settings.current().accountId }
                    val meJob = async { container.repository.cachedMe() }
                    val accountsJob = async { container.repository.cachedAccounts() }
                    Triple(savedJob.await(), meJob.await(), accountsJob.await())
                }
                if (saved != null || cachedMe != null || !cachedAccounts.isNullOrEmpty()) {
                    val initialSelected = cachedAccounts?.firstOrNull { it.id == saved }?.id
                        ?: saved
                        ?: cachedAccounts?.maxByOrNull { if ("owner" in it.roles || "admin" in it.roles) 1 else 0 }?.id
                    _state.update { cur ->
                        cur.copy(
                            me = cur.me ?: cachedMe,
                            accounts = cur.accounts.ifEmpty { cachedAccounts.orEmpty() },
                            accountId = cur.accountId ?: initialSelected,
                        )
                    }
                }
                val (me, accounts) = coroutineScope {
                    val meJob = async { container.repository.me() }
                    val accountsJob = async { container.repository.accounts() }
                    meJob.await() to accountsJob.await()
                }
                val current = _state.value.accountId ?: container.settings.settings.value.accountId ?: saved
                val selected = accounts.firstOrNull { it.id == current }?.id
                    ?: accounts.maxByOrNull { if ("owner" in it.roles || "admin" in it.roles) 1 else 0 }?.id
                _state.update { it.copy(me = me, accounts = accounts, accountId = selected, error = null) }
                if (selected != current || (saved == null && selected != null)) {
                    container.settings.update { it.copy(accountId = selected) }
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) return@launch
                // userMessage() consumes the error body, so read it once and log the result.
                val message = err.userMessage(getApplication<Application>())
                dev.finalish.core.util.AppLog.w("Session load failed: $message", err)
                _state.update { it.copy(error = message) }
            }
        }
    }

    fun selectAccount(id: String) {
        _state.update { it.copy(accountId = id) }
        container.settings.update { it.copy(accountId = id) }
    }

    /** The full cleanup (transfers, caches, notifications, reports, log) runs from [AppContainer.endSession]. */
    fun signOut() {
        container.auth.signOut()
    }

    /** The app files were shared from ("Gallery"), when Android tells us. */
    var incomingSource: String? = null
        private set

    fun offerUploads(shared: List<Uri>, source: String? = null) {
        // Strict allowlist: only accept content:// URIs whose provider does not belong to our own
        // app (rejecting file://, userinfo@ authority tricks like 0@dev.finalish.files, and any
        // ContentProvider owned by this package).
        val app = getApplication<Application>()
        val pkg = app.packageName
        val pm = app.packageManager
        val uris = shared.filter { uri ->
            isSafeSharedUploadUri(uri, pkg) { authority ->
                runCatching { pm.resolveContentProvider(authority, 0)?.packageName }.getOrNull()
            }
        }
        if (uris.isEmpty()) return
        incomingSource = source
        _incomingUploads.value = uris
    }

    fun consumeUploads() {
        _incomingUploads.value = emptyList()
    }

    fun openLink(url: String) {
        _deepLink.value = url
    }

    fun consumeLink() {
        _deepLink.value = null
    }

    companion object {
        val Factory = viewModelFactory { initializer { SessionViewModel(application, container) } }
    }
}

/**
 * Allowlist check for URIs shared into the app via ACTION_SEND / ACTION_SEND_MULTIPLE.
 * Accepts only `content://` URIs whose authority (with any `userinfo@` prefix stripped) is
 * neither our own FileProvider (`$packageName.files`) nor any ContentProvider owned by [packageName].
 */
internal fun isSafeSharedUploadUri(
    uri: Uri,
    packageName: String,
    resolveProviderPackage: (String) -> String?,
): Boolean {
    if (!uri.scheme.equals("content", ignoreCase = true)) return false
    val rawAuthority = uri.authority?.takeIf { it.isNotBlank() } ?: return false
    val cleanAuthority = rawAuthority.substringAfterLast('@')
    if (cleanAuthority.isBlank()) return false
    val ownFiles = "$packageName.files"
    if (cleanAuthority.equals(ownFiles, ignoreCase = true)) return false
    if (resolveProviderPackage(cleanAuthority)?.equals(packageName, ignoreCase = true) == true) return false
    return true
}
