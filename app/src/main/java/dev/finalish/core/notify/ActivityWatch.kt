package dev.finalish.core.notify

import androidx.core.content.edit
import dev.finalish.core.util.runCatchingCancellable
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import dev.finalish.core.notify.privateOnLockscreen
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.finalish.FinalishApp
import dev.finalish.R
import dev.finalish.core.model.Comment
import dev.finalish.core.model.author
import dev.finalish.core.network.AppJson
import dev.finalish.core.network.allPages
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * Notifications without a server: a periodic background check (Android's minimum is
 * ~15 minutes) for activity on what the user cares about:
 *  - new comments on files they opened or uploaded recently,
 *  - their uploads finishing processing,
 *  - their share links being opened.
 * Frame.io's webhooks would be instant but need a public server; this keeps the app
 * self-contained.
 */
@Serializable
data class WatchedFile(
    val fileId: String,
    val accountId: String,
    val projectId: String,
    val name: String,
    /** Newest comment already seen (ISO time); newer ones from others are notified. */
    val seenUntil: String? = null,
    /** Set for the user's own uploads until Frame.io finishes processing them. */
    val awaitingReady: Boolean = false,
    val touchedAt: Long = System.currentTimeMillis(),
    /** Comments from others since the user last opened the file (project card badge). */
    val unread: Int = 0,
    /** Last observed comment count for lightweight pre-check skipping. */
    val commentCount: Int? = null,
    /** Last observed file updatedAt for lightweight pre-check skipping. */
    val updatedAt: String? = null,
)

@Serializable
data class WatchedStack(
    val stackId: String,
    val accountId: String,
    val projectId: String,
    val name: String,
    val versionCount: Int,
    val touchedAt: Long = System.currentTimeMillis(),
)

@Serializable
data class WatchedShare(
    val shareId: String,
    val accountId: String,
    val projectId: String,
    val name: String,
    val seenUntil: String? = null,
    val touchedAt: Long = System.currentTimeMillis(),
)

/** One line in the Notifications screen (several comments on a file in one check are one event). */
@Serializable
data class ActivityEvent(
    val id: String,
    val kind: Kind,
    val accountId: String,
    val projectId: String,
    /** File or share link the event is about. */
    val title: String,
    val fileId: String? = null,
    val shareId: String? = null,
    /** Latest comment ID for direct jump from notifications. */
    val commentId: String? = null,
    /** Who did it, newest last; empty for the app's own events (an upload finished). */
    val actors: List<String> = emptyList(),
    val count: Int = 1,
    /** The latest comment's text, for mentions and replies. */
    val text: String? = null,
    val at: String,
    val read: Boolean = false,
) {
    enum class Kind { Comments, Replies, Mention, UploadReady, ShareViewed, NewVersion }
}

@Serializable
internal data class WatchState(
    val files: List<WatchedFile> = emptyList(),
    val shares: List<WatchedShare> = emptyList(),
    val stacks: List<WatchedStack> = emptyList(),
    val events: List<ActivityEvent> = emptyList(),
    /** Projects whose activity doesn't post phone notifications (still listed in Notifications). */
    val muted: Set<String> = emptySet(),
)

class ActivityWatch(private val context: Context, loadAsync: Boolean = false) {
    private val file = File(context.filesDir, "watch.json")
    private val lock = Any()
    private val sessionEpoch = java.util.concurrent.atomic.AtomicInteger()
    private val writer = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val ready = CompletableDeferred<Unit>()
    private val dirty = AtomicBoolean(false)
    private val flushQueued = AtomicBoolean(false)

    private var state = WatchState()
    private var isLoaded = false
    private var clearedBeforeLoad = false
    private val pendingUpdates = mutableListOf<(WatchState) -> WatchState>()

    internal fun session(): Int = sessionEpoch.get()
    internal fun isSession(epoch: Int): Boolean = sessionEpoch.get() == epoch

    /** Suspends until watch.json has been read from disk into memory. */
    suspend fun awaitLoaded() = ready.await()

    private fun readFromDisk(): WatchState =
        runCatching { AppJson.decodeFromString(WatchState.serializer(), file.readText()) }.getOrDefault(WatchState())

    /** New comments per project, for the "N new comments" badge on project cards. */
    private val _unread = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Int>>(emptyMap())
    val unreadByProject: kotlinx.coroutines.flow.StateFlow<Map<String, Int>> = _unread

    private fun unreadOf(s: WatchState): Map<String, Int> =
        s.files.filter { it.unread > 0 }.groupBy { it.projectId }.mapValues { (_, l) -> l.sumOf { it.unread } }

    private val _events = kotlinx.coroutines.flow.MutableStateFlow<List<ActivityEvent>>(emptyList())
    /** Everything the background check found, newest first. */
    val events: kotlinx.coroutines.flow.StateFlow<List<ActivityEvent>> = _events

    private val _muted = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    val mutedProjects: kotlinx.coroutines.flow.StateFlow<Set<String>> = _muted

    init {
        if (loadAsync) {
            // Queued first on the single-threaded writer so any queued flush runs after initial load.
            writer.launch { loadFromDisk() }
        } else {
            loadFromDisk()
        }
    }

    private fun loadFromDisk() {
        try {
            val disk = readFromDisk()
            synchronized(lock) {
                if (!clearedBeforeLoad && !isLoaded) {
                    val merged = pendingUpdates.fold(disk) { acc, fn -> fn(acc) }
                    val hadPending = pendingUpdates.isNotEmpty()
                    pendingUpdates.clear()
                    applyInMemory(merged)
                    isLoaded = true
                    if (hadPending) scheduleSave()
                } else {
                    pendingUpdates.clear()
                    isLoaded = true
                }
            }
        } finally {
            ready.complete(Unit)
        }
    }

    private fun prune(s: WatchState): WatchState {
        val now = System.currentTimeMillis()
        return s.copy(
            // Bounded: the most recently touched items, nothing idle for two weeks.
            files = s.files.filter { now - it.touchedAt < MAX_AGE_MS || it.awaitingReady }.sortedByDescending { it.touchedAt }.take(MAX_FILES),
            shares = s.shares.filter { now - it.touchedAt < MAX_AGE_MS }.sortedByDescending { it.touchedAt }.take(MAX_SHARES),
            stacks = s.stacks.filter { now - it.touchedAt < MAX_AGE_MS }.sortedByDescending { it.touchedAt }.take(MAX_STACKS),
            events = s.events.filter { now - parse(it.at).toEpochMilli() < EVENT_AGE_MS }.sortedByDescending { parse(it.at) }.take(MAX_EVENTS),
        )
    }

    private fun applyInMemory(s: WatchState) {
        val keep = prune(s)
        state = keep
        _unread.value = unreadOf(keep)
        _events.value = keep.events
        _muted.value = keep.muted
    }

    private fun scheduleSave() {
        dirty.set(true)
        if (flushQueued.compareAndSet(false, true)) {
            writer.launch { flushNow() }
        }
    }

    /** Atomically flushes dirty in-memory state to watch.json via a sibling temp file. */
    @Synchronized
    internal fun flushNow() {
        flushQueued.set(false)
        val toWrite = synchronized(lock) {
            if (!dirty.getAndSet(false)) return
            state
        }
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(AppJson.encodeToString(WatchState.serializer(), toWrite))
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    fun setMuted(projectId: String, muted: Boolean) = update { s -> s.copy(muted = if (muted) s.muted + projectId else s.muted - projectId) }

    fun markAllRead() = update { s -> s.copy(events = s.events.map { it.copy(read = true) }, files = s.files.map { it.copy(unread = 0) }) }

    fun markRead(eventId: String) = update { s -> s.copy(events = s.events.map { if (it.id == eventId) it.copy(read = true) else it }) }

    /** Clears unread count and marks all inbox events for [fileId] as read. */
    fun markFileRead(fileId: String) = update { s ->
        s.copy(
            files = s.files.map { if (it.fileId == fileId) it.copy(unread = 0) else it },
            events = s.events.map { if (it.fileId == fileId) it.copy(read = true) else it },
        )
    }

    /** The user looked at [fileId] and its comments up to [latestComment]. */
    fun watchFile(
        accountId: String,
        projectId: String,
        fileId: String,
        name: String,
        latestComment: String?,
        commentCount: Int? = null,
        updatedAt: String? = null,
    ) = update { s ->
        val old = s.files.firstOrNull { it.fileId == fileId }
        val seen = listOfNotNull(old?.seenUntil, latestComment).maxByOrNull { parse(it) }
        val item = WatchedFile(
            fileId = fileId,
            accountId = accountId,
            projectId = projectId,
            name = name,
            seenUntil = seen ?: Instant.now().toString(),
            awaitingReady = old?.awaitingReady == true,
            commentCount = commentCount ?: old?.commentCount,
            updatedAt = updatedAt ?: old?.updatedAt,
        )
        s.copy(
            files = listOf(item) + s.files.filterNot { it.fileId == fileId },
            events = s.events.map { if (it.fileId == fileId) it.copy(read = true) else it },
        )
    }

    /** The user opened a version stack: notify when new versions are added to it. */
    fun watchStack(accountId: String, projectId: String, stackId: String, name: String, versionCount: Int) = update { s ->
        val item = WatchedStack(stackId, accountId, projectId, name, versionCount)
        s.copy(
            stacks = listOf(item) + s.stacks.filterNot { it.stackId == stackId },
            events = s.events.map { if (it.fileId == stackId && it.kind == ActivityEvent.Kind.NewVersion) it.copy(read = true) else it },
        )
    }

    /** One of the user's uploads: tell them when it's ready, then watch its comments. */
    fun watchUpload(accountId: String, folderProjectId: String, fileId: String, name: String) = update { s ->
        val item = WatchedFile(fileId, accountId, folderProjectId, name, Instant.now().toString(), awaitingReady = true)
        s.copy(files = listOf(item) + s.files.filterNot { it.fileId == fileId })
    }

    fun watchShare(accountId: String, projectId: String, shareId: String, name: String) = update { s ->
        val old = s.shares.firstOrNull { it.shareId == shareId }
        // Links once watched without their project get it now (Notifications opens the project's links).
        if (old != null && old.projectId.isBlank() && projectId.isNotBlank()) s.copy(shares = s.shares.map { if (it.shareId == shareId) it.copy(projectId = projectId) else it })
        else if (old != null) s
        else s.copy(shares = listOf(WatchedShare(shareId, accountId, projectId, name, Instant.now().toString())) + s.shares)
    }

    internal fun snapshot(): WatchState = synchronized(lock) { state }

    /**
     * End of session: forgets the watched files and links, the events and muted projects (watch.json),
     * cancels all scheduled background check workers and removes posted notifications, so the next
     * account sees none of them.
     */
    fun clearAll() {
        sessionEpoch.incrementAndGet()
        synchronized(this) {
            synchronized(lock) {
                clearedBeforeLoad = true
                isLoaded = true
                pendingUpdates.clear()
                state = WatchState()
                dirty.set(false)
                _unread.value = emptyMap()
                _events.value = emptyList()
                _muted.value = emptySet()
            }
            file.delete()
            File(file.parentFile, "${file.name}.tmp").delete()
        }
        ready.complete(Unit)
        runCatching {
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(WORK)
            wm.cancelUniqueWork("$WORK-now")
            wm.cancelUniqueWork("$WORK-upload")
        }
        runCatching { prefs(context).edit(commit = true) { clear() } }
        runCatching { NotificationManagerCompat.from(context).cancelAll() }
    }

    /** Files the user opened (or uploaded) lately, newest first: Search shows them as "Recently opened". */
    fun recentlyOpened(accountId: String, limit: Int = 8): List<WatchedFile> =
        snapshot().files.filter { it.accountId == accountId }.sortedByDescending { it.touchedAt }.take(limit)

    internal fun update(deferFlush: Boolean = false, block: (WatchState) -> WatchState) {
        synchronized(lock) {
            if (!isLoaded) pendingUpdates += block
            applyInMemory(block(state))
            dirty.set(true)
            if (!deferFlush && isLoaded) scheduleSave()
        }
    }

    /** Updates watch state only if [epoch] is still the active session (guards background passes against sign-out). */
    internal fun updateIfSession(epoch: Int, deferFlush: Boolean = false, block: (WatchState) -> WatchState) {
        synchronized(lock) {
            if (sessionEpoch.get() != epoch) return
            if (!isLoaded) pendingUpdates += block
            applyInMemory(block(state))
            dirty.set(true)
            if (!deferFlush && isLoaded) scheduleSave()
        }
    }

    companion object {
        const val MAX_FILES = 30
        const val MAX_SHARES = 15
        const val MAX_STACKS = 20
        const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
        const val MAX_EVENTS = 200
        const val EVENT_AGE_MS = 30L * 24 * 60 * 60 * 1000
        internal fun parse(iso: String?): Instant = runCatching { Instant.parse(iso) }.getOrDefault(Instant.EPOCH)

        fun schedule(context: Context, enabled: Boolean) {
            val wm = WorkManager.getInstance(context)
            val prefs = prefs(context)
            if (!enabled) {
                wm.cancelUniqueWork(WORK)
                prefs.edit { clear() }
                return
            }
            if (!prefs.contains(KEY_SINCE)) prefs.edit { putLong(KEY_SINCE, System.currentTimeMillis()) }
            val req = PeriodicWorkRequestBuilder<ActivityCheckWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .build()
            wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, req)
        }

        /** A one-off check shortly after notifications are switched on (periodic runs can't be forced). */
        fun checkSoon(context: Context) {
            val req = androidx.work.OneTimeWorkRequestBuilder<ActivityCheckWorker>()
                .setInitialDelay(30, TimeUnit.SECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("$WORK-now", androidx.work.ExistingWorkPolicy.REPLACE, req)
        }

        /**
         * Checks soon after an upload so "Uploads ready" arrives about when Frame.io finishes processing,
         * not at the next periodic run. Retries at growing intervals because transcoding time varies.
         */
        fun checkAfterUpload(context: Context) {
            val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            fun step(delayS: Long) = androidx.work.OneTimeWorkRequestBuilder<ActivityCheckWorker>()
                .setInitialDelay(delayS, TimeUnit.SECONDS)
                .setConstraints(network)
                .build()
            // About 1, 3 and 8 minutes after the upload finishes.
            WorkManager.getInstance(context)
                .beginUniqueWork("$WORK-upload", androidx.work.ExistingWorkPolicy.REPLACE, step(60))
                .then(step(120))
                .then(step(300))
                .enqueue()
        }

        /** Called by every background run, so a stalled schedule can be spotted (see [backgroundStalled]). */
        internal fun markBackgroundRun(context: Context) =
            prefs(context).edit { putLong(KEY_LAST_RUN, System.currentTimeMillis()) }

        /**
         * True when checks are switched on but none has run in the background for a while: some phones
         * (Xiaomi, Oppo, ...) stop background work for apps without autostart, so device notifications
         * never come even though the Notifications screen fills up when the app is opened.
         */
        fun backgroundStalled(context: Context, now: Long = System.currentTimeMillis()): Boolean {
            val prefs = prefs(context)
            val since = prefs.getLong(KEY_SINCE, 0L)
            if (since == 0L) return false
            return now - maxOf(since, prefs.getLong(KEY_LAST_RUN, 0L)) > STALLED_MS
        }

        private fun prefs(context: Context) = context.getSharedPreferences(WORK, Context.MODE_PRIVATE)
        private const val KEY_SINCE = "scheduled-since"
        private const val KEY_LAST_RUN = "last-background-run"
        private const val STALLED_MS = 2L * 60 * 60 * 1000
        private const val WORK = "activity-check"
    }
}

/** The periodic check. Sequential and capped to stay well inside API rate limits. */
class ActivityCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        ActivityWatch.markBackgroundRun(applicationContext)
        ActivityCheck(applicationContext).run()
        return Result.success()
    }
}

/**
 * One pass over the watched files and links: records what's new for the Notifications
 * screen and, when the app isn't on screen, posts phone notifications. Also run on
 * pull-to-refresh in Notifications.
 */
class ActivityCheck internal constructor(
    private val context: Context,
    private val watch: ActivityWatch,
    private val repo: dev.finalish.core.data.FrameioRepository,
    private val api: dev.finalish.core.network.FrameioApi,
    private val loadSettings: suspend () -> dev.finalish.core.data.AppSettings,
    private val isSignedIn: () -> Boolean,
    private val isForeground: suspend () -> Boolean = {
        withContext(Dispatchers.Main) {
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
    },
) {
    constructor(context: Context) : this(
        context = context,
        watch = FinalishApp.container(context).activityWatch,
        repo = FinalishApp.container(context).repository,
        api = FinalishApp.container(context).api,
        loadSettings = { FinalishApp.container(context).settings.current() },
        isSignedIn = { FinalishApp.container(context).auth.state.value is dev.finalish.core.auth.AuthState.SignedIn },
    )

    /** One pass at a time: overlapping passes would count the same new comments twice. */
    suspend fun run() {
        if (!running.tryLock()) return
        try {
            pass()
        } finally {
            running.unlock()
        }
    }

    internal suspend fun pass() = withContext(Dispatchers.IO) {
        watch.awaitLoaded()
        val epoch = watch.session()
        val settings = loadSettings()
        if (!settings.notifications || !isSessionActive(epoch)) return@withContext
        // Short-circuit before any HTTP calls when nothing is watched.
        val initial = watch.snapshot()
        if (initial.files.isEmpty() && initial.shares.isEmpty() && initial.stacks.isEmpty()) return@withContext
        try {
            val (me, reachable) = coroutineScope {
                val meJob = async { runCatchingCancellable { repo.me() }.getOrNull() }
                val accJob = async { runCatchingCancellable { repo.accounts().map { it.id }.toSet() }.getOrNull() }
                meJob.await() to accJob.await()
            }
            if (!isSessionActive(epoch)) return@withContext
            // While the app is on screen, comments show up live: record them, but don't buzz.
            val foreground = isForeground()
            // Only watch items from the accounts this user can still reach (e.g. after switching Adobe IDs);
            // anything else would just 401 every 15 minutes, so it's dropped.
            if (reachable != null) {
                watch.updateIfSession(epoch, deferFlush = true) { s ->
                    s.copy(
                        files = s.files.filter { it.accountId in reachable },
                        shares = s.shares.filter { it.accountId in reachable },
                        stacks = s.stacks.filter { it.accountId in reachable },
                    )
                }
            }
            val state = watch.snapshot()
            val quiet = { projectId: String -> foreground || projectId in state.muted }
            // First run (or after an update): fill Notifications with the last two weeks, already read.
            backfill = state.events.isEmpty()

            val gate = Semaphore(3)
            coroutineScope {
                val fileJobs = state.files.mapNotNull { w ->
                    if (!settings.notifyComments && !w.awaitingReady) null
                    else async {
                        gate.withPermit {
                            if (!isSessionActive(epoch)) return@withPermit
                            runCatchingCancellable { checkFile(epoch, w, me, quiet, settings.notifyComments, settings.notifyUploads) }
                        }
                    }
                }
                val shareJobs = if (settings.notifyShareViews) {
                    state.shares.map { s ->
                        async {
                            gate.withPermit {
                                if (!isSessionActive(epoch)) return@withPermit
                                runCatchingCancellable { checkShare(epoch, s, me?.id, quiet(s.projectId)) }
                            }
                        }
                    }
                } else emptyList()
                val stackJobs = if (settings.notifyComments || settings.notifyUploads) {
                    state.stacks.map { st ->
                        async {
                            gate.withPermit {
                                if (!isSessionActive(epoch)) return@withPermit
                                runCatchingCancellable { checkStack(epoch, st, quiet(st.projectId)) }
                            }
                        }
                    }
                } else emptyList()
                (fileJobs + shareJobs + stackJobs).awaitAll()
            }
        } finally {
            // Single atomic flush at the end of the pass for all updates collected above.
            watch.flushNow()
        }
    }

    private fun isSessionActive(epoch: Int): Boolean =
        watch.isSession(epoch) && isSignedIn()

    private var backfill = false

    private fun record(epoch: Int, events: List<ActivityEvent>) {
        if (events.isEmpty() || !isSessionActive(epoch)) return
        watch.updateIfSession(epoch, deferFlush = true) { s ->
            s.copy(events = events + s.events.filterNot { e -> events.any { it.id == e.id } })
        }
    }

    /** [quietFor] is asked per project, after an upload's project is known (so muting it applies). */
    private suspend fun checkFile(epoch: Int, watched: WatchedFile, me: dev.finalish.core.model.User?, quietFor: (String) -> Boolean, comments: Boolean, uploads: Boolean) {
        var w = watched
        if (w.awaitingReady || w.projectId.isBlank()) {
            val f = try {
                api.file(w.accountId, w.fileId).data
            } catch (e: retrofit2.HttpException) {
                // Deleted before it was processed: stop asking about it every 15 minutes.
                if (e.code() == 404 && isSessionActive(epoch)) {
                    watch.updateIfSession(epoch, deferFlush = true) { s -> s.copy(files = s.files.filterNot { it.fileId == w.fileId }) }
                }
                throw e
            }
            if (!isSessionActive(epoch)) return
            // Uploads are watched before their project is known: keep it as soon as Frame.io reports it,
            // ready or not, so comments on a file still processing count for (and link to) its project.
            if (f.projectId.isNotBlank() && f.projectId != w.projectId) {
                watch.updateIfSession(epoch, deferFlush = true) { s -> s.copy(files = s.files.map { if (it.fileId == w.fileId) it.copy(projectId = f.projectId) else it }) }
                w = w.copy(projectId = f.projectId)
            }
            val ready = f.media.status == null || f.media.status == "transcoded"
            if (w.awaitingReady && ready) {
                if (uploads) {
                    record(epoch, listOf(ActivityEvent("ready:${w.fileId}", ActivityEvent.Kind.UploadReady, w.accountId, w.projectId, w.name, fileId = w.fileId, at = Instant.now().toString())))
                    if (!quietFor(w.projectId) && isSessionActive(epoch)) {
                        val link = Notifier.viewLink(w.projectId, w.fileId)
                        Notifier.post(
                            context, "ready:${w.fileId}",
                            title = w.name, text = context.getString(R.string.core_notify_upload_ready),
                            link = link,
                            actions = if (link == null) emptyList() else listOf(
                                Notifier.openAction(context, "ready:${w.fileId}", link),
                                Notifier.shareAction(context, "ready:${w.fileId}", w.name, link),
                            ),
                        )
                    }
                }
                watch.updateIfSession(epoch, deferFlush = true) { s -> s.copy(files = s.files.map { if (it.fileId == w.fileId) it.copy(awaitingReady = false) else it }) }
                w = w.copy(awaitingReady = false)
            }
        }
        val quiet = quietFor(w.projectId)
        if (!comments || !isSessionActive(epoch)) return
        // Lightweight pre-check: when we have a baseline commentCount/updatedAt and aren't backfilling,
        // inspect the file metadata first so quiet files skip paginated comments() requests.
        var latestCommentCount: Int? = w.commentCount
        var latestUpdatedAt: String? = w.updatedAt
        if (!backfill && (w.commentCount != null || w.updatedAt != null)) {
            val probe = try {
                api.file(w.accountId, w.fileId, include = "metadata").data
            } catch (e: retrofit2.HttpException) {
                if (e.code() == 404 && isSessionActive(epoch)) {
                    watch.updateIfSession(epoch, deferFlush = true) { s -> s.copy(files = s.files.filterNot { it.fileId == w.fileId }) }
                    return
                }
                null
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                null
            }
            if (!isSessionActive(epoch)) return
            if (probe != null) {
                val sameCount = w.commentCount != null && probe.commentCount != null && probe.commentCount == w.commentCount
                val sameUpdated = w.updatedAt != null && probe.updatedAt != null && probe.updatedAt == w.updatedAt
                latestCommentCount = probe.commentCount ?: latestCommentCount
                latestUpdatedAt = probe.updatedAt ?: latestUpdatedAt
                if (sameCount && sameUpdated) return
            }
        }
        val rawPage = try {
            allPages(
                first = { api.comments(w.accountId, w.fileId) },
                next = { api.comments(w.accountId, w.fileId, after = it) },
            )
        } catch (e: retrofit2.HttpException) {
            // File was deleted on Frame.io: stop polling its comments every 15 minutes.
            if (e.code() == 404 && isSessionActive(epoch)) {
                watch.updateIfSession(epoch, deferFlush = true) { s -> s.copy(files = s.files.filterNot { it.fileId == w.fileId }) }
            }
            throw e
        }
        if (!isSessionActive(epoch)) return
        // Resolve real guest reviewer names from the author cache / audit log instead of showing "Guest reviewer".
        val page = runCatchingCancellable { repo.nameGuestAuthors(w.accountId, rawPage) }.getOrDefault(rawPage)
        val all = page + page.flatMap { it.replies }
        val since = ActivityWatch.parse(w.seenUntil)
        val fresh = all.filter { ActivityWatch.parse(it.createdAt).isAfter(since) && it.owner?.id != me?.id }
        val newest = all.mapNotNull { it.createdAt }.maxByOrNull { ActivityWatch.parse(it) }
        record(epoch, eventsFor(w, page, fresh, me?.id))
        if (backfill) {
            val cutoff = Instant.now().minusMillis(ActivityWatch.MAX_AGE_MS)
            val earlier = all.filter { cm ->
                val t = ActivityWatch.parse(cm.createdAt)
                cm.owner?.id != me?.id && t.isAfter(cutoff) && !t.isAfter(since)
            }
            record(epoch, eventsFor(w, page, earlier, me?.id).map { it.copy(read = true) })
        }
        if (fresh.isNotEmpty() && !quiet && isSessionActive(epoch)) Notifier.comments(context, w, fresh)
        val countNow = latestCommentCount ?: all.size
        if ((newest != null && ActivityWatch.parse(newest).isAfter(since)) || countNow != w.commentCount || latestUpdatedAt != w.updatedAt) {
            if (isSessionActive(epoch)) {
                watch.updateIfSession(epoch, deferFlush = true) { s ->
                    s.copy(
                        files = s.files.map {
                            if (it.fileId == w.fileId) {
                                it.copy(
                                    seenUntil = if (newest != null && ActivityWatch.parse(newest).isAfter(since)) newest else it.seenUntil,
                                    unread = it.unread + fresh.size,
                                    commentCount = countNow,
                                    updatedAt = latestUpdatedAt ?: it.updatedAt,
                                )
                            } else it
                        },
                    )
                }
            }
        }
    }

    private suspend fun checkStack(epoch: Int, st: WatchedStack, quiet: Boolean) {
        val versions = try {
            allPages(
                first = { api.versionIds(st.accountId, st.stackId) },
                next = { api.versionIds(st.accountId, st.stackId, after = it) },
            )
        } catch (e: retrofit2.HttpException) {
            if (e.code() == 404 && isSessionActive(epoch)) {
                watch.updateIfSession(epoch, deferFlush = true) { s -> s.copy(stacks = s.stacks.filterNot { it.stackId == st.stackId }) }
            }
            throw e
        }
        if (!isSessionActive(epoch)) return
        val newCount = versions.size
        if (newCount > st.versionCount) {
            val added = newCount - st.versionCount
            val at = Instant.now().toString()
            record(
                epoch,
                listOf(
                    ActivityEvent(
                        id = "version:${st.stackId}:$newCount",
                        kind = ActivityEvent.Kind.NewVersion,
                        accountId = st.accountId,
                        projectId = st.projectId,
                        title = st.name,
                        fileId = st.stackId,
                        count = added,
                        at = at,
                    ),
                ),
            )
            if (!quiet && isSessionActive(epoch)) {
                val link = Notifier.viewLink(st.projectId, st.stackId)
                val text = if (added == 1) {
                    context.getString(R.string.core_notify_new_version_one, newCount)
                } else {
                    context.resources.getQuantityString(R.plurals.core_notify_new_versions, added, added, newCount)
                }
                Notifier.post(
                    context,
                    "version:${st.stackId}",
                    title = st.name,
                    text = text,
                    link = link,
                    actions = listOfNotNull(link?.let { Notifier.openAction(context, "version:${st.stackId}", it) }),
                )
            }
        }
        if (newCount != st.versionCount && isSessionActive(epoch)) {
            watch.updateIfSession(epoch, deferFlush = true) { s ->
                s.copy(stacks = s.stacks.map { if (it.stackId == st.stackId) it.copy(versionCount = newCount) else it })
            }
        }
    }

    private suspend fun checkShare(epoch: Int, w: WatchedShare, me: String?, quiet: Boolean) {
        val events = api.shareActivities(w.accountId, w.shareId).data
        if (!isSessionActive(epoch)) return
        val since = ActivityWatch.parse(w.seenUntil)
        val views = events.filter { it.type == "share_viewed" && ActivityWatch.parse(it.insertedAt).isAfter(since) && it.user?.id != me }
        if (views.isNotEmpty()) {
            val who = views.mapNotNull { it.user?.displayName }.distinct()
            val newestView = views.mapNotNull { it.insertedAt }.maxByOrNull { ActivityWatch.parse(it) } ?: Instant.now().toString()
            record(epoch, listOf(ActivityEvent("share:${w.shareId}:$newestView", ActivityEvent.Kind.ShareViewed, w.accountId, w.projectId, w.name, shareId = w.shareId, actors = who, count = views.size, at = newestView)))
            if (!quiet && isSessionActive(epoch)) {
                val res = context.resources
                val text = when {
                    who.isEmpty() && views.size == 1 -> context.getString(R.string.core_notify_share_opened_someone)
                    who.isEmpty() -> res.getQuantityString(R.plurals.core_notify_share_opened_times, views.size, views.size)
                    who.size == 1 -> context.getString(R.string.core_notify_share_opened_by, who[0])
                    else -> res.getQuantityString(R.plurals.core_notify_share_opened_by_others, who.size - 1, who[0], who.size - 1)
                }
                val link = Notifier.shareLink(w.projectId, w.shareId)
                Notifier.post(
                    context,
                    "share:${w.shareId}",
                    title = w.name,
                    text = text,
                    link = link,
                    actions = listOf(Notifier.openAction(context, "share:${w.shareId}", link)),
                )
            }
        }
        val newest = events.mapNotNull { it.insertedAt }.maxByOrNull { ActivityWatch.parse(it) }
        if (newest != null && ActivityWatch.parse(newest).isAfter(since) && isSessionActive(epoch)) {
            watch.updateIfSession(epoch, deferFlush = true) { s -> s.copy(shares = s.shares.map { if (it.shareId == w.shareId) it.copy(seenUntil = newest) else it }) }
        }
    }

    companion object {
        private val running = kotlinx.coroutines.sync.Mutex()

        /**
         * Splits new comments on a file like Frame.io's inbox: mentions of you, replies to
         * your comments, and everything else as "left N comments".
         */
        internal fun eventsFor(w: WatchedFile, page: List<Comment>, fresh: List<Comment>, me: String?): List<ActivityEvent> {
            if (fresh.isEmpty()) return emptyList()
            val mine = page.filter { me != null && it.owner?.id == me }.flatMap { p -> p.replies.map { it.id } }.toSet()
            val mentions = fresh.filter { cm -> me != null && cm.mentions.any { it.userId == me } }
            val replies = fresh.filter { it.id in mine && it !in mentions }
            val rest = fresh - mentions.toSet() - replies.toSet()
            fun event(kind: ActivityEvent.Kind, list: List<Comment>): ActivityEvent? {
                if (list.isEmpty()) return null
                val sorted = list.sortedBy { ActivityWatch.parse(it.createdAt) }
                val last = sorted.last()
                return ActivityEvent(
                    id = "${kind.name}:${w.fileId}:${last.id}",
                    kind = kind,
                    accountId = w.accountId,
                    projectId = w.projectId,
                    title = w.name,
                    fileId = w.fileId,
                    commentId = last.id,
                    actors = sorted.mapNotNull { it.author.displayName }.distinct(),
                    count = sorted.size,
                    text = last.text.takeIf { it.isNotBlank() && kind != ActivityEvent.Kind.Comments },
                    at = last.createdAt ?: Instant.now().toString(),
                )
            }
            return listOfNotNull(
                event(ActivityEvent.Kind.Mention, mentions),
                event(ActivityEvent.Kind.Replies, replies),
                event(ActivityEvent.Kind.Comments, rest),
            )
        }
    }
}

internal object Notifier {
    private const val CHANNEL = "activity"

    /** Null while the project isn't known: `project//view/…` wouldn't parse and would open the browser. */
    fun viewLink(projectId: String, fileId: String, commentId: String? = null): String? {
        if (projectId.isBlank()) return null
        val base = "https://next.frame.io/project/$projectId/view/$fileId"
        return if (commentId.isNullOrBlank()) base else "$base?comment_id=${java.net.URLEncoder.encode(commentId, "UTF-8")}"
    }

    /** Deep link that opens the share's editor inside [SharesRoute] when the project is known. */
    fun shareLink(projectId: String, shareId: String): String =
        if (projectId.isBlank()) "https://next.frame.io/share/$shareId"
        else "https://next.frame.io/project/$projectId/shares/$shareId"

    fun comments(context: Context, w: WatchedFile, fresh: List<Comment>) {
        val sorted = fresh.sortedBy { ActivityWatch.parse(it.createdAt) }
        val authors = sorted.map { it.author.displayName(context) }.distinct()
        val title = if (sorted.size == 1) {
            authors.firstOrNull()?.let { context.getString(R.string.core_notify_commented, it) } ?: context.getString(R.string.core_notify_new_comment)
        } else {
            context.resources.getQuantityString(R.plurals.core_notify_new_comments, sorted.size, sorted.size)
        }
        val style = NotificationCompat.InboxStyle().setBigContentTitle("$title · ${w.name}")
        sorted.takeLast(5).forEach { style.addLine("${it.author.displayName(context)}: ${it.text}") }
        val link = viewLink(w.projectId, w.fileId, commentId = sorted.last().id)
        post(
            context, "comments:${w.fileId}",
            title = "$title · ${w.name}",
            text = sorted.last().let { "${it.author.displayName(context)}: ${it.text}" },
            link = link,
            style = if (sorted.size > 1) style else NotificationCompat.BigTextStyle().bigText(sorted.last().text),
            actions = listOfNotNull(
                link?.let { openAction(context, "comments:${w.fileId}", it) },
                markReadAction(context, "comments:${w.fileId}", w.fileId),
            ),
        )
    }

    private fun openIntent(context: Context, link: String?): Intent =
        (link?.let { Intent(Intent.ACTION_VIEW, it.toUri()).setPackage(context.packageName) }
            ?: context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun openAction(context: Context, key: String, link: String): NotificationCompat.Action =
        NotificationCompat.Action(
            0, context.getString(R.string.core_notify_open),
            PendingIntent.getActivity(context, ("open" + key).hashCode(), openIntent(context, link), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
        )

    fun markReadAction(context: Context, key: String, fileId: String): NotificationCompat.Action {
        val i = Intent(context, NotificationActionReceiver::class.java)
            .setAction(NotificationActionReceiver.MARK_READ)
            .putExtra(NotificationActionReceiver.EXTRA_KEY, key)
            .putExtra(NotificationActionReceiver.EXTRA_FILE, fileId)
        return NotificationCompat.Action(
            0, context.getString(R.string.core_notify_mark_read),
            PendingIntent.getBroadcast(context, ("read" + key).hashCode(), i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
        )
    }

    /** "Share" on a finished upload: hands its Frame.io link to any app. */
    fun shareAction(context: Context, key: String, title: String, link: String): NotificationCompat.Action {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link).putExtra(Intent.EXTRA_SUBJECT, title)
        val chooser = Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return NotificationCompat.Action(
            0, context.getString(R.string.core_notify_share),
            PendingIntent.getActivity(context, ("share" + key).hashCode(), chooser, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
        )
    }

    fun post(
        context: Context,
        key: String,
        title: String,
        text: String,
        link: String?,
        style: NotificationCompat.Style? = null,
        actions: List<NotificationCompat.Action> = emptyList(),
    ) {
        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        ensureChannel(context)
        // Tapping opens the file in the app (same route as a pasted next.frame.io link).
        val intent = openIntent(context, link)
        val pi = PendingIntent.getActivity(context, key.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(context, CHANNEL)
            .privateOnLockscreen(context, CHANNEL, R.string.core_notify_public_activity)
            .setSmallIcon(R.drawable.ic_stat_finalish)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(style)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .apply { actions.forEach { addAction(it) } }
            .build()
        runCatching { nm.notify(key, 0, n) }
    }

    private fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.core_notify_channel_activity), NotificationManager.IMPORTANCE_DEFAULT)
                    .apply { description = context.getString(R.string.core_notify_channel_activity_desc) },
            )
        }
    }
}

/**
 * "Mark as read" on a comments notification: dismiss it and clear the project badge's
 * count for the file. "Cancel" and "Cancel all" on the upload notification, through
 * TransferManager.cancelUpload like Transfers (the upload shows as cancelled, its half-made file
 * is checked and removed, and it never resumes).
 */
class NotificationActionReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == CANCEL_UPLOADS) {
            val c = dev.finalish.FinalishApp.container(context)
            val pending = goAsync()
            c.appScope.launch {
                try {
                    c.transfers.awaitLoaded()
                    c.transfers.uploads.value
                        .filter { it.state == dev.finalish.core.transfer.TransferState.Queued || it.state == dev.finalish.core.transfer.TransferState.Running }
                        .forEach { c.transferManager.cancelUpload(it.id) }
                } finally {
                    pending?.finish()
                }
            }
            return
        }
        if (intent.action == CANCEL_UPLOAD) {
            val id = intent.getStringExtra(EXTRA_UPLOAD) ?: return
            val c = dev.finalish.FinalishApp.container(context)
            val pending = goAsync()
            c.appScope.launch {
                try {
                    c.transfers.awaitLoaded()
                    c.transferManager.cancelUpload(id)
                } finally {
                    pending?.finish()
                }
            }
            return
        }
        if (intent.action != MARK_READ) return
        intent.getStringExtra(EXTRA_KEY)?.let { NotificationManagerCompat.from(context).cancel(it, 0) }
        val fileId = intent.getStringExtra(EXTRA_FILE) ?: return
        val c = dev.finalish.FinalishApp.container(context)
        val pending = goAsync()
        c.appScope.launch {
            try {
                c.activityWatch.awaitLoaded()
                c.activityWatch.markFileRead(fileId)
                withContext(Dispatchers.IO) { c.activityWatch.flushNow() }
            } finally {
                pending?.finish()
            }
        }
    }

    companion object {
        const val MARK_READ = "dev.finalish.MARK_READ"
        const val CANCEL_UPLOADS = "dev.finalish.CANCEL_UPLOADS"
        const val CANCEL_UPLOAD = "dev.finalish.CANCEL_UPLOAD"
        const val EXTRA_UPLOAD = "upload"
        const val EXTRA_KEY = "key"
        const val EXTRA_FILE = "file"
    }
}
