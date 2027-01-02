package dev.finalish.ui.viewer

import android.app.Application
import android.content.res.Configuration
import android.net.ConnectivityManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Forward5
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Replay5
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.Player
import dev.finalish.R
import dev.finalish.core.data.AppSettings
import dev.finalish.core.data.FrameioRepository
import dev.finalish.core.data.SettingsStore
import dev.finalish.core.data.TimeFormat
import dev.finalish.core.model.Asset
import dev.finalish.core.model.MediaKind
import dev.finalish.core.network.userMessage
import dev.finalish.core.transfer.TransferState
import dev.finalish.core.transfer.TransferStore
import dev.finalish.core.util.Format
import dev.finalish.ui.application
import dev.finalish.ui.components.RemoteImage
import dev.finalish.ui.components.pressable
import dev.finalish.ui.container
import dev.finalish.ui.home.Chip
import dev.finalish.ui.theme.Palette
import dev.finalish.ui.theme.TimecodeStyle
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class CompareUiState(
    val left: Asset? = null,
    val right: Asset? = null,
    /** Version numbers (V1 = oldest) when both files belong to the same stack. */
    val leftVersion: Int? = null,
    val rightVersion: Int? = null,
    val leftOfflinePath: String? = null,
    val rightOfflinePath: String? = null,
    val ready: Boolean = false,
    /** Why the two files couldn't load (offline, removed…); the screen offers Retry. */
    val error: String? = null,
    /** Which side is audible (0 = A, 1 = B); both keep playing, so switching never breaks the flow. */
    val listening: Int = 1,
    /** True while the user expects playback to be running (stays true across buffering barrier pauses). */
    val isPlaying: Boolean = false,
    /** Manual sync offset of B relative to A in milliseconds (`B_pos = A_pos + offsetMs`). */
    val offsetMs: Long = 0L,
    /** Exact frame offset for video stepping (avoids cumulative rounding drift at 23.976 / 29.97 fps). */
    val offsetFrames: Int = 0,
)

sealed interface CompareEvent {
    data class Bind(val accountId: String, val leftId: String, val rightId: String) : CompareEvent
    data class Retry(val accountId: String, val leftId: String, val rightId: String) : CompareEvent
    data object Pause : CompareEvent
    data object TogglePlay : CompareEvent
    data class Listen(val side: Int) : CompareEvent
    data class Nudge(val ms: Long) : CompareEvent
    data class Seek(val ms: Long, val exact: Boolean) : CompareEvent
    data class Step(val frames: Int) : CompareEvent
    data class AdjustOffsetFrames(val deltaFrames: Int) : CompareEvent
    data class AdjustOffsetMs(val deltaMs: Long) : CompareEvent
    data object ResetOffset : CompareEvent
}

/** Outcome of one tick of the A/B sync controller (pure & unit-testable). */
internal enum class CompareSyncAction {
    PauseForBuffering,
    InSync,
    SpeedUpFollower,
    SlowDownFollower,
    SeekFollower,
    FollowerWaitingBeforeStart,
    FollowerEnded,
    AllEnded,
}

internal data class CompareSyncDecision(
    val action: CompareSyncAction,
    val seekTargetMs: Long? = null,
)

/**
 * Finished, or sought to its last frame while paused: the player isn't ENDED then until it plays.
 * [withinMs]: a redraw (see PlayerController.redraw) leaves it 50 ms before the end.
 */
private fun isAtEnd(posMs: Long, durationMs: Long, state: Int, withinMs: Long = 0L): Boolean =
    state == Player.STATE_ENDED || (durationMs > 0L && posMs >= durationMs - withinMs)

private const val LAST_FRAME_MS = 60L

/**
 * Pure sync-loop decision for studio A/B playback:
 * - Audible [leaderPosMs] is NEVER speed-adjusted (zero pitch-glitch).
 * - If either active player is buffering, pauses the other (both-ready barrier).
 * - Handles unequal durations and [signedFollowerOffsetMs] (`follower_target = leader + signedFollowerOffsetMs`).
 */
internal fun computeCompareSync(
    leaderPosMs: Long,
    leaderDurationMs: Long,
    leaderState: Int,
    followerPosMs: Long,
    followerDurationMs: Long,
    followerState: Int,
    signedFollowerOffsetMs: Long,
): CompareSyncDecision {
    val leaderInactive = leaderState == Player.STATE_IDLE || isAtEnd(leaderPosMs, leaderDurationMs, leaderState)
    val followerInactive = followerState == Player.STATE_IDLE || isAtEnd(followerPosMs, followerDurationMs, followerState)
    if (leaderInactive && followerInactive) {
        return CompareSyncDecision(CompareSyncAction.AllEnded)
    }

    val rawTarget = leaderPosMs + signedFollowerOffsetMs
    val followerPastEnd = followerDurationMs > 0L && rawTarget >= followerDurationMs
    val followerBeforeStart = rawTarget < 0L

    // If the leader finished or failed (STATE_IDLE), let the active follower keep advancing.
    val followerDone = followerPastEnd || followerInactive
    if (leaderInactive && followerDone) return CompareSyncDecision(CompareSyncAction.AllEnded)
    if (leaderInactive || (!followerDone && isAtEnd(leaderPosMs, leaderDurationMs, leaderState, LAST_FRAME_MS))) {
        return CompareSyncDecision(CompareSyncAction.InSync)
    }

    // Both-ready barrier: if either active side is buffering, pause the other until both are ready.
    val leaderBuffering = leaderState == Player.STATE_BUFFERING
    val followerBuffering = followerState == Player.STATE_BUFFERING && !followerBeforeStart && !followerPastEnd
    if (leaderBuffering || followerBuffering) {
        return CompareSyncDecision(CompareSyncAction.PauseForBuffering)
    }

    if (followerBeforeStart) {
        return CompareSyncDecision(CompareSyncAction.FollowerWaitingBeforeStart, seekTargetMs = 0L)
    }
    if (followerPastEnd || followerInactive) {
        return CompareSyncDecision(CompareSyncAction.FollowerEnded)
    }

    val diff = rawTarget - followerPosMs
    return when {
        abs(diff) > 800L -> CompareSyncDecision(CompareSyncAction.SeekFollower, seekTargetMs = rawTarget.coerceAtLeast(0L))
        diff > 35L -> CompareSyncDecision(CompareSyncAction.SpeedUpFollower)
        diff < -35L -> CompareSyncDecision(CompareSyncAction.SlowDownFollower)
        else -> CompareSyncDecision(CompareSyncAction.InSync)
    }
}

/**
 * True when [offsetMs] is negative and A is still in its initial slate before B starts (`A + offset < 0`):
 * A must drive playback temporarily while B waits paused at 0ms, even if B is selected as audible.
 */
internal fun shouldDriveLeftBeforeRightStarts(leftPosMs: Long, leftState: Int, offsetMs: Long): Boolean =
    offsetMs < 0L && leftPosMs + offsetMs < 0L && leftState != Player.STATE_ENDED && leftState != Player.STATE_IDLE

/** Clamps manual sync [offsetMs] within `[-leftDurationMs, +rightDurationMs]` when durations are known. */
internal fun clampCompareOffsetMs(offsetMs: Long, leftDurationMs: Long, rightDurationMs: Long): Long {
    var clamped = offsetMs
    if (leftDurationMs > 0L && clamped < -leftDurationMs) clamped = -leftDurationMs
    if (rightDurationMs > 0L && clamped > rightDurationMs) clamped = rightDurationMs
    return clamped
}

/** Max timeline span across A and B, accounting for [offsetMs] (`B = A + offsetMs`) with no dead tail. */
internal fun compareMaxDurationMs(leftDurationMs: Long, rightDurationMs: Long, offsetMs: Long = 0L): Long {
    val rightSpanOnA = if (rightDurationMs > 0L) (rightDurationMs - offsetMs).coerceAtLeast(0L) else 0L
    return maxOf(leftDurationMs.coerceAtLeast(0L), rightSpanOnA)
}

/** Resolves timeline position in A's coordinate space; never jumps back to A's end when pausing past it. */
internal fun resolveCompareTimelinePositionMs(
    leftPosMs: Long,
    leftDurationMs: Long,
    leftState: Int,
    rightPosMs: Long,
    rightDurationMs: Long,
    offsetMs: Long,
): Long {
    val leftEnded = leftDurationMs > 0L && isAtEnd(leftPosMs, leftDurationMs, leftState, LAST_FRAME_MS)
    val maxDur = compareMaxDurationMs(leftDurationMs, rightDurationMs, offsetMs).coerceAtLeast(1L)
    val rightOnA = (rightPosMs - offsetMs).coerceIn(0L, maxDur)
    return if (leftEnded && rightDurationMs > 0L && rightOnA > leftPosMs) rightOnA else leftPosMs
}

/** Discreet mismatch badge when A and B differ in FPS or nominal resolution (e.g. `24fps · 25fps`). */
internal fun compareMismatchBadge(
    left: Asset?,
    right: Asset?,
    leftPlayerFps: Float = 0f,
    rightPlayerFps: Float = 0f,
    leftHeight: Int = 0,
    rightHeight: Int = 0,
): String? {
    if (left == null || right == null || left.kind != MediaKind.Video || right.kind != MediaKind.Video) return null
    val parts = mutableListOf<String>()
    val fpsA = left.metadataFps()?.takeIf { it > 1.0 } ?: leftPlayerFps.takeIf { it > 1f }?.toDouble()
    val fpsB = right.metadataFps()?.takeIf { it > 1.0 } ?: rightPlayerFps.takeIf { it > 1f }?.toDouble()
    if (fpsA != null && fpsB != null && abs(fpsA - fpsB) > 0.05) {
        parts += "${formatCompactFps(fpsA)}fps · ${formatCompactFps(fpsB)}fps"
    }
    val resA = assetNominalHeight(left, leftHeight)
    val resB = assetNominalHeight(right, rightHeight)
    if (resA != null && resB != null && resA != resB) {
        parts += "${resA}p · ${resB}p"
    }
    return parts.joinToString("  |  ").ifEmpty { null }
}

private fun assetNominalHeight(asset: Asset, decodedHeight: Int): Int? {
    val w = asset.meta("Resolution - Width")?.doubleValue?.toInt()
    val h = asset.meta("Resolution - Height")?.doubleValue?.toInt()
    if (w != null && h != null && w > 0 && h > 0) return Rendition.nominalHeight(w, h) ?: minOf(w, h)
    return decodedHeight.takeIf { it > 0 }
}

private fun formatCompactFps(fps: Double): String =
    if (abs(fps - fps.roundToInt()) < 0.01) fps.roundToInt().toString()
    else String.format(Locale.US, "%.2f", fps).trimEnd('0').trimEnd('.')

class CompareViewModel(
    app: Application,
    private val repo: FrameioRepository,
    private val settingsStore: SettingsStore? = null,
    private val transfers: TransferStore? = null,
    private val http: OkHttpClient = OkHttpClient(),
    newPlayer: () -> PlayerController,
) : AndroidViewModel(app) {

    /** Backwards-compatible constructor for tests that only pass app, repo and player factory. */
    constructor(app: Application, repo: FrameioRepository, newPlayer: () -> PlayerController) :
        this(app, repo, settingsStore = null, transfers = null, http = OkHttpClient(), newPlayer = newPlayer)

    private val leftRenditions = Renditions(http, viewModelScope)
    private val rightRenditions = Renditions(http, viewModelScope)
    private val leftFailedUrls = mutableSetOf<String>()
    private val rightFailedUrls = mutableSetOf<String>()

    val left = newPlayer().also { p ->
        p.onError = { failed, _ -> handleSideError(isLeft = true, failed = failed, controller = p) }
    }
    val right = newPlayer().also { p ->
        p.onError = { failed, _ -> handleSideError(isLeft = false, failed = failed, controller = p) }
    }

    private val _state = MutableStateFlow(CompareUiState())
    val state: StateFlow<CompareUiState> = _state.asStateFlow()
    private val fallbackSettings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> get() = settingsStore?.settings ?: fallbackSettings

    /** Logical timeline position in A's coordinate space (stays continuous even when A ends before B). */
    var timelinePositionMs by mutableLongStateOf(0L)
        private set

    private var bound = false

    fun onEvent(e: CompareEvent) {
        when (e) {
            is CompareEvent.Bind -> bind(e.accountId, e.leftId, e.rightId)
            is CompareEvent.Retry -> {
                bound = false
                leftFailedUrls.clear()
                rightFailedUrls.clear()
                _state.update { it.copy(error = null) }
                bind(e.accountId, e.leftId, e.rightId)
            }
            CompareEvent.Pause -> pauseAll()
            CompareEvent.TogglePlay -> toggle()
            is CompareEvent.Listen -> listen(e.side)
            is CompareEvent.Nudge -> nudge(e.ms)
            is CompareEvent.Seek -> seekTimeline(e.ms, e.exact)
            is CompareEvent.Step -> step(e.frames)
            is CompareEvent.AdjustOffsetFrames -> adjustOffsetFrames(e.deltaFrames)
            is CompareEvent.AdjustOffsetMs -> adjustOffsetMs(e.deltaMs)
            CompareEvent.ResetOffset -> resetOffset()
        }
    }

    /** Frames per second of the left side: master metadata first, then decoder info, then 24. */
    fun fps(): Double = _state.value.left?.metadataFps()?.takeIf { it > 1.0 } ?: left.fps(24.0)

    /** Max timeline duration across both sides, taking manual offset into account. */
    fun maxDurationMs(): Long = compareMaxDurationMs(left.durationMs, right.durationMs, _state.value.offsetMs)

    /** Updates live playhead positions each animation frame. */
    fun syncPositions() {
        left.syncPosition()
        right.syncPosition()
        timelinePositionMs = resolveCompareTimelinePositionMs(
            leftPosMs = left.positionMs,
            leftDurationMs = left.durationMs,
            leftState = left.player.playbackState,
            rightPosMs = right.positionMs,
            rightDurationMs = right.durationMs,
            offsetMs = _state.value.offsetMs,
        )
    }

    private fun isMetered(): Boolean = runCatching {
        getApplication<Application>().getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered
    }.getOrDefault(false)

    private fun handleSideError(isLeft: Boolean, failed: String?, controller: PlayerController): Boolean {
        val f = if (isLeft) _state.value.left else _state.value.right
        val tried = if (isLeft) leftFailedUrls else rightFailedUrls
        val probe = if (isLeft) leftRenditions else rightRenditions
        if (failed != null) tried += failed
        val fallback = f?.let { nextFallbackUrl(it, failed, probe.isOriginalPlayable(it), tried) } ?: return false
        controller.reload(fallback, controller.currentPositionMs, play = controller.player.playWhenReady)
        return true
    }

    private fun bind(account: String, leftId: String, rightId: String) {
        if (bound) return
        bound = true
        viewModelScope.launch {
            dev.finalish.core.util.runCatchingCancellable {
                val (a, b) = coroutineScope {
                    val leftJob = async { repo.fileNow(account, leftId) }
                    val rightJob = async { repo.fileNow(account, rightId) }
                    leftJob.await() to rightJob.await()
                }
                val offlineA = transfers?.download(a.id)?.takeIf { it.state == TransferState.Done }?.localPath
                    ?.takeIf { File(it).exists() }
                val offlineB = transfers?.download(b.id)?.takeIf { it.state == TransferState.Done }?.localPath
                    ?.takeIf { File(it).exists() }
                _state.update { it.copy(left = a, right = b, leftOfflinePath = offlineA, rightOfflinePath = offlineB) }

                launch {
                    val stack = a.parentId?.takeIf { it == b.parentId } ?: return@launch
                    val headFirst = runCatching { repo.versionsNow(account, stack) }.getOrNull() ?: return@launch
                    fun number(id: String) = headFirst.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { headFirst.size - it }
                    _state.update { it.copy(leftVersion = number(a.id), rightVersion = number(b.id)) }
                }

                val quality = settings.value.quality
                listOf(Triple(a, left, Pair(offlineA, leftRenditions)), Triple(b, right, Pair(offlineB, rightRenditions)))
                    .forEach { (f, p, extra) ->
                        val (offlinePath, probe) = extra
                        if (f.kind == MediaKind.Video) probe.probe(f)
                        val url = offlinePath?.let { "file://$it" }
                            ?: if (f.kind == MediaKind.Audio) audioStreamUrl(f)
                            else probe.pickStreamUrl(f, quality, ::isMetered)
                        if ((f.kind == MediaKind.Video || f.kind == MediaKind.Audio) && url != null) {
                            p.load(url, autoplay = false)
                        }
                    }
                // Video: hear the right side (B). Audio: start on take A and switch at will.
                listen(if (a.kind == MediaKind.Audio) 0 else 1)
                _state.update { it.copy(ready = true) }
            }.onFailure { e -> _state.update { it.copy(error = e.userMessage()) } }
        }
    }

    /**
     * Studio sync loop: runs while user playback intent ([CompareUiState.isPlaying]) is true.
     * - Only adjusts speed (`0.9f`/`1.1f`) on the **muted** follower, never on the audible leader (no pitch glitch).
     * - Pauses the ready side while the other side is buffering (both-ready barrier).
     * - Lets the longer side finish naturally when the shorter side reaches `STATE_ENDED`.
     */
    suspend fun followWhilePlaying() {
        fun PlayerController.canResume(): Boolean =
            error == null && player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE

        while (_state.value.isPlaying) {
            val listening = _state.value.listening
            val offsetMs = _state.value.offsetMs
            // When offset is negative and A is still in its initial slate before B begins, drive
            // temporarily on A so B waits paused at 0ms instead of jumping A past its slate.
            val driveLeftForSlate = shouldDriveLeftBeforeRightStarts(
                leftPosMs = left.player.currentPosition,
                leftState = left.player.playbackState,
                offsetMs = offsetMs,
            )
            val leftLeads = driveLeftForSlate || listening == 0
            val leader = if (leftLeads) left else right
            val follower = if (leftLeads) right else left
            // Leader is always at 1.0x to avoid pitch glitches on the audible track.
            if (leader.speed != 1f) leader.setPlaybackSpeed(1f)
            // follower_target = leader + signedOffset (when A leads: B = A + offset; when B leads: A = B - offset).
            val signedOffset = if (leftLeads) offsetMs else -offsetMs

            val decision = computeCompareSync(
                leaderPosMs = leader.player.currentPosition,
                leaderDurationMs = leader.durationMs,
                leaderState = if (leader.error != null) Player.STATE_IDLE else leader.player.playbackState,
                followerPosMs = follower.player.currentPosition,
                followerDurationMs = follower.durationMs,
                followerState = if (follower.error != null) Player.STATE_IDLE else follower.player.playbackState,
                signedFollowerOffsetMs = signedOffset,
            )

            when (decision.action) {
                CompareSyncAction.AllEnded -> {
                    pauseAll()
                    break
                }
                CompareSyncAction.PauseForBuffering -> {
                    if (leader.player.playbackState != Player.STATE_BUFFERING && leader.player.playWhenReady) {
                        leader.pause()
                    }
                    if (follower.player.playbackState != Player.STATE_BUFFERING && follower.player.playWhenReady) {
                        follower.pause()
                    }
                    if (follower.speed != 1f) follower.setPlaybackSpeed(1f)
                }
                CompareSyncAction.FollowerWaitingBeforeStart -> {
                    if (leader.canResume() && !leader.player.playWhenReady) leader.play()
                    if (follower.player.playWhenReady) follower.pause()
                    if (follower.player.currentPosition > 20L) follower.seekTo(0L)
                    if (follower.speed != 1f) follower.setPlaybackSpeed(1f)
                }
                CompareSyncAction.FollowerEnded -> {
                    if (leader.canResume() && !leader.player.playWhenReady) leader.play()
                    if (follower.speed != 1f) follower.setPlaybackSpeed(1f)
                }
                CompareSyncAction.SeekFollower -> {
                    if (leader.canResume() && !leader.player.playWhenReady) leader.play()
                    if (follower.canResume() && !follower.player.playWhenReady) follower.play()
                    decision.seekTargetMs?.let { follower.seekTo(it) }
                    if (follower.speed != 1f) follower.setPlaybackSpeed(1f)
                }
                CompareSyncAction.SpeedUpFollower -> {
                    if (leader.canResume() && !leader.player.playWhenReady) leader.play()
                    if (follower.canResume() && !follower.player.playWhenReady) follower.play()
                    if (follower.speed != 1.1f) follower.setPlaybackSpeed(1.1f)
                }
                CompareSyncAction.SlowDownFollower -> {
                    if (leader.canResume() && !leader.player.playWhenReady) leader.play()
                    if (follower.canResume() && !follower.player.playWhenReady) follower.play()
                    if (follower.speed != 0.9f) follower.setPlaybackSpeed(0.9f)
                }
                CompareSyncAction.InSync -> {
                    if (leader.canResume() && !leader.player.playWhenReady) leader.play()
                    if (follower.canResume() && !follower.player.playWhenReady) follower.play()
                    if (follower.speed != 1f) follower.setPlaybackSpeed(1f)
                }
            }
            delay(200)
        }
        if (left.speed != 1f) left.setPlaybackSpeed(1f)
        if (right.speed != 1f) right.setPlaybackSpeed(1f)
    }

    private fun listen(side: Int) {
        val clamped = side.coerceIn(0, 1)
        _state.update { it.copy(listening = clamped) }
        left.setVolume(clamped != 0)
        right.setVolume(clamped != 1)
        // Immediately restore 1.0x on the newly audible side so switching never sounds pitch-shifted.
        if (clamped == 0 && left.speed != 1f) left.setPlaybackSpeed(1f)
        if (clamped == 1 && right.speed != 1f) right.setPlaybackSpeed(1f)
    }

    private fun seekTimeline(ms: Long, exact: Boolean) {
        val maxDur = maxDurationMs().takeIf { it > 0L } ?: Long.MAX_VALUE
        val targetA = ms.coerceIn(0L, maxDur)
        val offset = _state.value.offsetMs
        val targetB = (targetA + offset).coerceAtLeast(0L)
        left.scrubTo(targetA, exact)
        right.scrubTo(targetB, exact)
        timelinePositionMs = targetA
    }

    private fun step(frames: Int) {
        pauseAll()
        val f = fps()
        val offset = _state.value.offsetMs
        val leftDur = left.durationMs
        val targetA = if (leftDur <= 0L || timelinePositionMs < leftDur || (timelinePositionMs == leftDur && frames < 0)) {
            left.stepFrames(frames, f)
            // Use the synchronously updated left.positionMs (NOT asynchronous player.currentPosition).
            left.positionMs
        } else {
            val frameMs = 1000.0 / f
            val next = (timelinePositionMs + (frames * frameMs).roundToLong()).coerceIn(0L, maxDurationMs().coerceAtLeast(0L))
            left.seekTo(next.coerceAtMost(leftDur))
            next
        }
        val targetB = (targetA + offset).coerceAtLeast(0L)
        right.seekTo(targetB)
        timelinePositionMs = targetA
    }

    private fun nudge(ms: Long) {
        val targetA = (timelinePositionMs + ms).coerceAtLeast(0L)
        seekTimeline(targetA, exact = true)
    }

    private fun adjustOffsetFrames(deltaFrames: Int) {
        val f = fps()
        val candidateFrames = _state.value.offsetFrames + deltaFrames
        val candidateMs = Format.framesToMs(candidateFrames, f)
        val clampedMs = clampCompareOffsetMs(candidateMs, left.durationMs, right.durationMs)
        val clampedFrames = if (clampedMs == candidateMs) candidateFrames else Format.msToFrame(clampedMs, f)
        _state.update { it.copy(offsetFrames = clampedFrames, offsetMs = clampedMs) }
        right.seekTo((timelinePositionMs + clampedMs).coerceAtLeast(0L))
    }

    private fun adjustOffsetMs(deltaMs: Long) {
        val clampedMs = clampCompareOffsetMs(_state.value.offsetMs + deltaMs, left.durationMs, right.durationMs)
        _state.update { it.copy(offsetMs = clampedMs) }
        right.seekTo((timelinePositionMs + clampedMs).coerceAtLeast(0L))
    }

    private fun resetOffset() {
        _state.update { it.copy(offsetFrames = 0, offsetMs = 0L) }
        right.seekTo(timelinePositionMs.coerceAtLeast(0L))
    }

    private fun pauseAll() {
        _state.update { it.copy(isPlaying = false) }
        left.pause()
        right.pause()
        if (left.speed != 1f) left.setPlaybackSpeed(1f)
        if (right.speed != 1f) right.setPlaybackSpeed(1f)
    }

    private fun toggle() {
        if (_state.value.isPlaying || left.isPlaying || right.isPlaying) {
            pauseAll()
        } else {
            val leftEnded = left.player.playbackState == Player.STATE_ENDED
            val rightEnded = right.player.playbackState == Player.STATE_ENDED
            // Restart from the top only when both sides have finished (or single-duration end).
            val atEnd = (leftEnded && rightEnded) ||
                (maxDurationMs() > 0L && timelinePositionMs >= maxDurationMs() - 50L)
            if (atEnd) {
                val offset = _state.value.offsetMs
                left.seekTo(0L)
                right.seekTo(offset.coerceAtLeast(0L))
                timelinePositionMs = 0L
            }
            _state.update { it.copy(isPlaying = true) }
            val offset = _state.value.offsetMs
            val targetB = timelinePositionMs + offset
            if (left.durationMs <= 0L || timelinePositionMs < left.durationMs) left.play()
            if (targetB >= 0L && (right.durationMs <= 0L || targetB < right.durationMs)) right.play()
        }
    }

    override fun onCleared() {
        left.release()
        right.release()
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                val app = application
                val c = container
                CompareViewModel(app, c.repository, c.settings, c.transfers, c.baseHttp) {
                    PlayerController(app, maxBufferMs = 15_000)
                }
            }
        }
    }
}

@Composable
fun CompareScreen(
    accountId: String,
    leftId: String,
    rightId: String,
    onBack: () -> Unit,
    vm: CompareViewModel = viewModel(factory = CompareViewModel.Factory),
) {
    LaunchedEffect(Unit) { vm.onEvent(CompareEvent.Bind(accountId, leftId, rightId)) }
    val state by vm.state.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val numbers = state.leftVersion to state.rightVersion
    var wipe by rememberSaveable { mutableStateOf(true) }
    var split by rememberSaveable { mutableFloatStateOf(0.5f) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var zoomOffset by remember { mutableStateOf(Offset.Zero) }
    // Reset pan offset when toggling Wipe <-> Side-by-side so zoom stays within the new pane bounds.
    LaunchedEffect(wipe) { zoomOffset = Offset.Zero }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val a = state.left
    val b = state.right
    val error = state.error

    val anyPlaying = state.isPlaying || vm.left.isPlaying || vm.right.isPlaying
    LaunchedEffect(anyPlaying) {
        if (anyPlaying) while (true) withFrameMillis { vm.syncPositions() }
        else vm.syncPositions()
    }
    LaunchedEffect(state.isPlaying) { if (state.isPlaying) vm.followWhilePlaying() }

    // Pause when the app goes to the background, like the viewer.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) vm.onEvent(CompareEvent.Pause) }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }

    val fps = vm.fps()
    val sourceTc = remember(a, fps) { a?.sourceTimecode(fps) ?: SourceTimecode() }
    val isAudio = a?.kind == MediaKind.Audio
    val isVideo = a?.kind == MediaKind.Video
    val timeFormat = if (isAudio && settings.timeFormat == TimeFormat.Frames) TimeFormat.Standard else settings.timeFormat
    val timeLabel: (Long) -> String = { ms -> formatTime(ms, fps, timeFormat, sourceTc.startFrame, sourceTc.dropFrame) }

    val mismatchBadge = compareMismatchBadge(
        left = a, right = b,
        leftPlayerFps = vm.left.frameRate, rightPlayerFps = vm.right.frameRate,
        leftHeight = vm.left.videoHeight, rightHeight = vm.right.videoHeight,
    )

    // Keyboard shortcuts (Space, K, ←/→ frame-step, A/B audio switch).
    val keyFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { keyFocus.requestFocus() } }
    val onKey: (androidx.compose.ui.input.key.KeyEvent) -> Boolean = onKey@{ e ->
        if (e.type != KeyEventType.KeyDown) return@onKey false
        when (e.key) {
            Key.A -> { vm.onEvent(CompareEvent.Listen(0)); return@onKey true }
            Key.B -> { vm.onEvent(CompareEvent.Listen(1)); return@onKey true }
            else -> Unit
        }
        val action = playerKeyFor(e.key, e.isShiftPressed) ?: return@onKey false
        if (!isVideo && !isAudio) return@onKey false
        when (action) {
            PlayerKey.TogglePlay -> vm.onEvent(CompareEvent.TogglePlay)
            PlayerKey.Pause -> vm.onEvent(CompareEvent.Pause)
            PlayerKey.StepBack -> if (isAudio) vm.onEvent(CompareEvent.Nudge(-5_000)) else vm.onEvent(CompareEvent.Step(-1))
            PlayerKey.StepForward -> if (isAudio) vm.onEvent(CompareEvent.Nudge(5_000)) else vm.onEvent(CompareEvent.Step(1))
            PlayerKey.Back, PlayerKey.JumpBack -> vm.onEvent(CompareEvent.Nudge(if (isAudio) -5_000 else -1_000))
            PlayerKey.JumpForward -> vm.onEvent(CompareEvent.Nudge(if (isAudio) 5_000 else 1_000))
            else -> return@onKey false
        }
        true
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(keyFocus)
            .focusable()
            .onKeyEvent(onKey),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .height(56.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.viewer_back)) }
            Column(Modifier.weight(1f)) {
                Text(
                    if (isAudio) stringResource(R.string.viewer_compare_takes) else stringResource(R.string.viewer_compare_versions),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                mismatchBadge?.let { badge ->
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.Amber,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!isAudio) Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(end = 8.dp)) {
                Chip(stringResource(R.string.viewer_compare_wipe), wipe) { wipe = true }
                Chip(stringResource(R.string.viewer_compare_side_by_side), !wipe) { wipe = false }
            }
        }

        val listening = state.listening
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (a != null && b != null && isAudio) {
                AudioTakes(
                    a = a, b = b, numbers = numbers, listening = listening,
                    leftOfflinePath = state.leftOfflinePath, rightOfflinePath = state.rightOfflinePath,
                    vm = vm, modifier = Modifier.fillMaxSize(),
                )
            } else if ((a == null || b == null) && error != null) {
                dev.finalish.ui.components.ErrorState(error, onRetry = { vm.onEvent(CompareEvent.Retry(accountId, leftId, rightId)) })
            } else if (a == null || b == null) {
                CircularProgressIndicator(color = Palette.AccentBright, strokeWidth = 2.dp)
            } else if (wipe) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .clipToBounds()
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (zoomScale > 1.01f) {
                                        zoomScale = 1f
                                        zoomOffset = Offset.Zero
                                    } else {
                                        zoomScale = 2.5f
                                    }
                                },
                            )
                        }
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val touchSlop = viewConfiguration.touchSlop
                                val handleX = size.width * split
                                val nearHandle = abs(down.position.x - handleX) < 36.dp.toPx()
                                val canStartWipe = zoomScale <= 1.01f || nearHandle
                                var wipeActive = false
                                var sawMulti = false
                                var horizAccum = 0f
                                do {
                                    val event = awaitPointerEvent()
                                    val multi = event.changes.size > 1
                                    if (multi) {
                                        sawMulti = true
                                        wipeActive = false
                                    }
                                    val centroid = event.calculateCentroid(useCurrent = true)
                                    if (sawMulti || (!wipeActive && zoomScale > 1.01f && !nearHandle)) {
                                        if (centroid.isSpecified) {
                                            val zoom = event.calculateZoom()
                                            val pan = event.calculatePan()
                                            val nextScale = (zoomScale * zoom).coerceIn(1f, 4f)
                                            val z = nextScale / zoomScale
                                            val c = centroid - Offset(size.width / 2f, size.height / 2f)
                                            val anchored = c * (1 - z) + zoomOffset * z + pan
                                            val maxX = size.width * (nextScale - 1) / 2f
                                            val maxY = size.height * (nextScale - 1) / 2f
                                            if (anchored.x.isFinite() && anchored.y.isFinite()) {
                                                zoomOffset = Offset(anchored.x.coerceIn(-maxX, maxX), anchored.y.coerceIn(-maxY, maxY))
                                                zoomScale = nextScale
                                            }
                                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                                        }
                                    } else if (canStartWipe) {
                                        val first = event.changes.firstOrNull()
                                        if (first != null && !first.isConsumed && first.positionChanged()) {
                                            if (!wipeActive) {
                                                horizAccum += first.position.x - first.previousPosition.x
                                                if (abs(horizAccum) > touchSlop) wipeActive = true
                                            }
                                            if (wipeActive && size.width > 0) {
                                                first.consume()
                                                split = sanitizeFraction(first.position.x / size.width, fallback = 0.5f)
                                            }
                                        }
                                    }
                                } while (event.changes.any { it.pressed })
                                if (zoomScale < 1.02f) {
                                    zoomScale = 1f
                                    zoomOffset = Offset.Zero
                                }
                            }
                        },
                ) {
                    CompareLayer(
                        b, vm.right, zoomScale, zoomOffset,
                        Modifier.fillMaxSize().drawWithContent {
                            clipRect(left = size.width * split) { this@drawWithContent.drawContent() }
                        },
                    )
                    CompareLayer(
                        a, vm.left, zoomScale, zoomOffset,
                        Modifier.fillMaxSize().drawWithContent {
                            clipRect(right = size.width * split) { this@drawWithContent.drawContent() }
                        },
                    )
                    WipeHandle(fraction = { split }, onSplit = { split = it })
                    Label(numbers.first, a, Modifier.align(Alignment.TopStart).padding(12.dp), fallback = "A")
                    Label(numbers.second, b, Modifier.align(Alignment.TopEnd).padding(12.dp), fallback = "B", end = true)
                    if (zoomScale > 1.01f) {
                        CompareZoomResetChip(zoomScale, Modifier.align(Alignment.BottomStart).padding(12.dp)) {
                            zoomScale = 1f
                            zoomOffset = Offset.Zero
                        }
                    }
                }
            } else {
                val syncZoomMod = Modifier
                    .clipToBounds()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (zoomScale > 1.01f) {
                                    zoomScale = 1f
                                    zoomOffset = Offset.Zero
                                } else {
                                    zoomScale = 2.5f
                                }
                            },
                        )
                    }
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            do {
                                val event = awaitPointerEvent()
                                val multi = event.changes.size > 1
                                val centroid = event.calculateCentroid(useCurrent = true)
                                if ((multi || zoomScale > 1.01f) && centroid.isSpecified) {
                                    val zoom = event.calculateZoom()
                                    val pan = event.calculatePan()
                                    val nextScale = (zoomScale * zoom).coerceIn(1f, 4f)
                                    val z = nextScale / zoomScale
                                    val c = centroid - Offset(size.width / 2f, size.height / 2f)
                                    val anchored = c * (1 - z) + zoomOffset * z + pan
                                    val maxX = size.width * (nextScale - 1) / 2f
                                    val maxY = size.height * (nextScale - 1) / 2f
                                    if (anchored.x.isFinite() && anchored.y.isFinite()) {
                                        zoomOffset = Offset(anchored.x.coerceIn(-maxX, maxX), anchored.y.coerceIn(-maxY, maxY))
                                        zoomScale = nextScale
                                    }
                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                }
                            } while (event.changes.any { it.pressed })
                            if (zoomScale < 1.02f) {
                                zoomScale = 1f
                                zoomOffset = Offset.Zero
                            }
                        }
                    }
                val content: @Composable (Modifier) -> Unit = { m ->
                    Box(m.then(syncZoomMod)) {
                        CompareLayer(a, vm.left, zoomScale, zoomOffset, Modifier.fillMaxSize())
                        Label(numbers.first, a, Modifier.align(Alignment.TopStart).padding(8.dp), fallback = "A")
                    }
                    Box(m.then(syncZoomMod)) {
                        CompareLayer(b, vm.right, zoomScale, zoomOffset, Modifier.fillMaxSize())
                        Label(numbers.second, b, Modifier.align(Alignment.TopStart).padding(8.dp), fallback = "B")
                    }
                }
                Box(Modifier.fillMaxSize()) {
                    if (landscape) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        content(Modifier.weight(1f).fillMaxHeight())
                    } else Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        content(Modifier.weight(1f).fillMaxWidth())
                    }
                    if (zoomScale > 1.01f) {
                        CompareZoomResetChip(zoomScale, Modifier.align(Alignment.BottomStart).padding(12.dp)) {
                            zoomScale = 1f
                            zoomOffset = Offset.Zero
                        }
                    }
                }
            }
        }

        val maxDuration = vm.maxDurationMs()
        if (isAudio) {
            Column(
                Modifier
                    .navigationBarsPadding()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                SyncOffsetBar(
                    isVideo = false,
                    offsetFrames = state.offsetFrames,
                    offsetMs = state.offsetMs,
                    onDecrement = { vm.onEvent(CompareEvent.AdjustOffsetMs(-100L)) },
                    onIncrement = { vm.onEvent(CompareEvent.AdjustOffsetMs(100L)) },
                    onReset = { vm.onEvent(CompareEvent.ResetOffset) },
                )
                Timeline(
                    positionMs = { vm.timelinePositionMs },
                    durationMs = maxDuration,
                    bufferedMs = { maxOf(vm.left.bufferedMs, vm.right.bufferedMs) },
                    markers = emptyList(),
                    selectedMarker = null,
                    scrubSheet = null,
                    timeLabel = timeLabel,
                    onScrubStart = { vm.onEvent(CompareEvent.Pause) },
                    onScrub = { ms, exact -> vm.onEvent(CompareEvent.Seek(ms, exact)) },
                    onMarkerTap = {},
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
                    LiveText({ timeLabel(vm.timelinePositionMs) }, style = TimecodeStyle, color = Palette.TextSecondary, modifier = Modifier.weight(1f))
                    IconButton(onClick = { vm.onEvent(CompareEvent.Nudge(-5_000)) }) { Icon(Icons.Rounded.Replay5, stringResource(R.string.viewer_back_5_seconds)) }
                    Box(
                        Modifier.size(48.dp).clip(CircleShape).background(Color.White).pressable({ vm.onEvent(CompareEvent.TogglePlay) }, scaleTo = 0.88f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, stringResource(if (state.isPlaying) R.string.viewer_pause else R.string.viewer_play), tint = Color.Black)
                    }
                    IconButton(onClick = { vm.onEvent(CompareEvent.Nudge(5_000)) }) { Icon(Icons.Rounded.Forward5, stringResource(R.string.viewer_forward_5_seconds)) }
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                        AudioSwitchPill(listening = listening, onListen = { vm.onEvent(CompareEvent.Listen(it)) })
                    }
                }
            }
        }
        if (isVideo) {
            Column(
                Modifier
                    .navigationBarsPadding()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                SyncOffsetBar(
                    isVideo = true,
                    offsetFrames = state.offsetFrames,
                    offsetMs = state.offsetMs,
                    onDecrement = { vm.onEvent(CompareEvent.AdjustOffsetFrames(-1)) },
                    onIncrement = { vm.onEvent(CompareEvent.AdjustOffsetFrames(1)) },
                    onReset = { vm.onEvent(CompareEvent.ResetOffset) },
                )
                Timeline(
                    positionMs = { vm.timelinePositionMs },
                    durationMs = maxDuration,
                    bufferedMs = { maxOf(vm.left.bufferedMs, vm.right.bufferedMs) },
                    markers = emptyList(),
                    selectedMarker = null,
                    scrubSheet = a.mediaLinks?.scrubSheet,
                    timeLabel = timeLabel,
                    onScrubStart = { vm.onEvent(CompareEvent.Pause) },
                    onScrub = { ms, exact -> vm.onEvent(CompareEvent.Seek(ms, exact)) },
                    onMarkerTap = {},
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
                    LiveText({ timeLabel(vm.timelinePositionMs) }, style = TimecodeStyle, color = Palette.TextSecondary, modifier = Modifier.weight(1f))
                    IconButton(onClick = { vm.onEvent(CompareEvent.Step(-1)) }) { Icon(Icons.Rounded.ChevronLeft, stringResource(R.string.viewer_previous_frame)) }
                    Box(
                        Modifier.size(48.dp).clip(CircleShape).background(Color.White).pressable({ vm.onEvent(CompareEvent.TogglePlay) }, scaleTo = 0.88f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, stringResource(if (state.isPlaying) R.string.viewer_pause else R.string.viewer_play), tint = Color.Black)
                    }
                    IconButton(onClick = { vm.onEvent(CompareEvent.Step(1)) }) { Icon(Icons.Rounded.ChevronRight, stringResource(R.string.viewer_next_frame)) }
                    // A | B audio switch for video too (matches studio audio take compare).
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                        AudioSwitchPill(listening = listening, onListen = { vm.onEvent(CompareEvent.Listen(it)) })
                    }
                }
            }
        }
    }
}

/** A | B segmented audio selector shared by Video and Audio compare bars. */
@Composable
private fun AudioSwitchPill(listening: Int, onListen: (Int) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.clip(RoundedCornerShape(12.dp)).background(Palette.Surface3).padding(3.dp)) {
        listOf("A", "B").forEachIndexed { i, l ->
            Box(
                Modifier.size(38.dp, 32.dp).clip(RoundedCornerShape(9.dp))
                    .background(if (listening == i) Palette.Accent else Color.Transparent)
                    .pressable({ onListen(i) }, scaleTo = 0.92f),
                contentAlignment = Alignment.Center,
            ) {
                Text(l, style = MaterialTheme.typography.labelLarge, color = if (listening == i) Palette.OnAccent else Palette.TextSecondary)
            }
        }
    }
}

/** Compact sync offset adjustment bar (`-` | `Offset 0f` | `+`) for comparing versions with different slates. */
@Composable
private fun SyncOffsetBar(
    isVideo: Boolean,
    offsetFrames: Int,
    offsetMs: Long,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    onReset: () -> Unit,
) {
    val nonZero = if (isVideo) offsetFrames != 0 else offsetMs != 0L
    val valueText = if (isVideo) {
        val sign = if (offsetFrames > 0) "+" else ""
        "${sign}${offsetFrames}f"
    } else {
        val sign = if (offsetMs > 0L) "+" else ""
        if (abs(offsetMs) >= 1000L) String.format(Locale.US, "%s%.1fs", sign, offsetMs / 1000.0)
        else "${sign}${offsetMs}ms"
    }
    Row(
        Modifier.fillMaxWidth().padding(bottom = 2.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.clip(RoundedCornerShape(10.dp)).background(Palette.Surface2).padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Rounded.Remove,
                stringResource(R.string.viewer_compare_offset_minus),
                tint = Palette.TextSecondary,
                modifier = Modifier.size(26.dp).clip(RoundedCornerShape(6.dp)).pressable(onDecrement, scaleTo = 0.88f).padding(4.dp),
            )
            Text(
                stringResource(R.string.viewer_compare_offset_value, valueText),
                style = TimecodeStyle,
                color = if (nonZero) Palette.AccentBright else Palette.TextSecondary,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .pressable(onReset, enabled = nonZero, scaleTo = 0.94f)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
            Icon(
                Icons.Rounded.Add,
                stringResource(R.string.viewer_compare_offset_plus),
                tint = Palette.TextSecondary,
                modifier = Modifier.size(26.dp).clip(RoundedCornerShape(6.dp)).pressable(onIncrement, scaleTo = 0.88f).padding(4.dp),
            )
        }
    }
}

@Composable
private fun CompareZoomResetChip(zoom: Float, modifier: Modifier = Modifier, onReset: () -> Unit) {
    Text(
        stringResource(R.string.viewer_zoom_chip, (zoom * 100).roundToInt()),
        style = MaterialTheme.typography.labelMedium,
        color = Color.White,
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0xB3000000))
            .pressable(onReset, scaleTo = 0.94f)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    )
}

@Composable
private fun CompareLayer(
    file: Asset,
    controller: PlayerController,
    zoomScale: Float,
    zoomOffset: Offset,
    modifier: Modifier,
) {
    Box(
        modifier
            .background(Color.Black)
            .graphicsLayer {
                scaleX = zoomScale
                scaleY = zoomScale
                translationX = zoomOffset.x
                translationY = zoomOffset.y
            },
        contentAlignment = Alignment.Center,
    ) {
        if (file.kind == MediaKind.Video) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Box(Modifier.aspectRatio(controller.videoAspect.coerceIn(0.3f, 4f), matchHeightConstraintsFirst = true)) {
                    VideoSurface(controller, Modifier.fillMaxSize())
                }
                // The paused first frame could stay black on one side of the wipe until Play:
                // draw it again once the video's size is known and the surface resized.
                LaunchedEffect(controller, controller.videoAspect) { controller.redraw() }
            }
        } else {
            RemoteImage(
                file.mediaLinks?.highQuality?.streamUrl ?: file.mediaLinks?.original?.inlineUrl ?: file.thumbnailUrl,
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        }
    }
}

/**
 * Two takes, one above the other, playing in sync; the one you hear is lit. Tap a take
 * (or A | B below) to switch without stopping, the way an A/B switch works in a studio.
 */
@Composable
private fun AudioTakes(
    a: Asset,
    b: Asset,
    numbers: Pair<Int?, Int?>,
    listening: Int,
    leftOfflinePath: String?,
    rightOfflinePath: String?,
    vm: CompareViewModel,
    modifier: Modifier,
) {
    Column(modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        listOf(
            Triple(a, vm.left, Pair(numbers.first, leftOfflinePath)),
            Triple(b, vm.right, Pair(numbers.second, rightOfflinePath)),
        ).forEachIndexed { i, (file, player, meta) ->
            val (version, offlinePath) = meta
            val on = listening == i
            val waveState = rememberWaveformState(file, offlinePath = offlinePath)
            val reducedMotion = dev.finalish.ui.theme.LocalReducedMotion.current
            var phase by remember { mutableFloatStateOf(0f) }
            val loading = waveState is WaveformState.Loading
            LaunchedEffect(loading, reducedMotion) {
                if (loading && !reducedMotion) {
                    while (true) { withFrameMillis { phase = it / 300f } }
                }
            }
            Column(
                Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(20.dp))
                    .background(if (on) Palette.AccentContainer else Palette.Surface2)
                    .border(1.5.dp, if (on) Palette.Accent else Color.Transparent, RoundedCornerShape(20.dp))
                    .pressable({ vm.onEvent(CompareEvent.Listen(i)) }, scaleTo = 0.98f)
                    .padding(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (i == 0) "A" else "B",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (on) Palette.OnAccent else Palette.TextSecondary,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(if (on) Palette.Accent else Palette.Surface3).padding(horizontal = 10.dp, vertical = 2.dp),
                    )
                    Spacer(Modifier.size(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(file.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(
                                version?.let { stringResource(R.string.viewer_version_short, it) },
                                (player.durationMs.takeIf { it > 0 } ?: file.meta("Duration")?.doubleValue?.let { (it * 1000).toLong() })
                                    ?.let { formatTime(it, 0.0, TimeFormat.Standard) },
                            )
                                .joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = Palette.TextTertiary,
                        )
                    }
                    if (on) Icon(Icons.AutoMirrored.Rounded.VolumeUp, stringResource(R.string.viewer_listening), tint = Palette.AccentBright)
                }
                Canvas(Modifier.weight(1f).fillMaxWidth().padding(top = 10.dp)) {
                    drawWaveform(
                        state = waveState,
                        progress = player.positionMs.toFloat() / player.durationMs.coerceAtLeast(1),
                        phase = phase,
                        played = if (on) Palette.Accent else Color.White.copy(alpha = 0.55f),
                        rest = Color.White.copy(alpha = if (on) 0.25f else 0.14f),
                    )
                }
            }
        }
        Text(
            stringResource(R.string.viewer_compare_audio_hint),
            style = MaterialTheme.typography.bodySmall, color = Palette.TextTertiary,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    }
}

@Composable
private fun WipeHandle(fraction: () -> Float, onSplit: (Float) -> Unit) {
    val handleDesc = stringResource(R.string.viewer_compare_wipe_handle)
    Box(
        Modifier
            .fillMaxSize()
            .semantics {
                val f = sanitizeFraction(fraction(), fallback = 0.5f)
                contentDescription = handleDesc
                progressBarRangeInfo = ProgressBarRangeInfo(f, 0f..1f)
                stateDescription = "${(f * 100).roundToInt()}%"
                setProgress { target ->
                    if (!target.isFinite()) return@setProgress false
                    onSplit(target.coerceIn(0f, 1f))
                    true
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val f = sanitizeFraction(fraction(), fallback = 0.5f)
            val x = size.width * f
            drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
            drawCircle(Color.White, 16.dp.toPx(), Offset(x, size.height / 2))
        }
    }
}

/** Version badge ("V2") with the file name in small type underneath. */
@Composable
private fun Label(version: Int?, file: Asset, modifier: Modifier, fallback: String, end: Boolean = false) {
    Column(
        modifier
            .widthIn(max = 220.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0x99000000))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalAlignment = if (end) Alignment.End else Alignment.Start,
    ) {
        Text(
            version?.let { stringResource(R.string.viewer_version_short, it) } ?: fallback,
            style = MaterialTheme.typography.labelLarge,
            color = if (version != null) Palette.AccentBright else Color.White,
        )
        Text(
            file.name,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.75f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
