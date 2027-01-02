package dev.finalish.ui.viewer

import android.os.SystemClock
import androidx.media3.common.PlaybackException

/** What to do after a playback error. */
internal sealed interface RecoveryStep {
    /** Same rendition, from a fresh link, after [delayMs]. */
    data class Refresh(val delayMs: Long) : RecoveryStep
    /** This rendition doesn't play: another one. */
    data object StepDown : RecoveryStep
    /** No connection for a while: leave the error on screen until the network is back. */
    data object GiveUp : RecoveryStep
}

/**
 * Tells a rendition that can't play from a connection or link problem. A dropped network or an
 * expired link says nothing about the rendition, so it is asked for again with a fresh link instead
 * of playing a lower quality for the rest of the viewing.
 */
internal class PlaybackRecovery(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private var networkErrors = 0
    private var linkErrors = 0
    private var readySince: Long? = null

    fun reset() {
        networkErrors = 0
        linkErrors = 0
        readySince = null
    }

    fun onReady() {
        if (readySince == null) readySince = clock()
    }

    /** [errorCode]: a [PlaybackException] one; [httpStatus]: the server's answer, if it gave one. */
    fun onError(errorCode: Int, httpStatus: Int? = null): RecoveryStep {
        // It played well since the last error: a new problem, with its own attempts.
        if (readySince?.let { clock() - it >= HEALTHY_MS } == true) reset()
        readySince = null
        // A server in trouble (5xx) or limiting requests (429) is like no connection: it passes.
        val busy = httpStatus != null && (httpStatus >= 500 || httpStatus == 429)
        return when {
            busy || errorCode in NETWORK_ERRORS -> NETWORK_DELAYS_MS.getOrNull(networkErrors++)?.let { RecoveryStep.Refresh(it) } ?: RecoveryStep.GiveUp
            // The server refused the link (403 when expired, 404…): a fresh one once, then it's the rendition.
            errorCode in IO_ERRORS -> if (linkErrors++ == 0) RecoveryStep.Refresh(0) else RecoveryStep.StepDown
            else -> RecoveryStep.StepDown
        }
    }

    companion object {
        val NETWORK_DELAYS_MS = listOf(1_000L, 3_000L, 5_000L, 10_000L, 20_000L, 30_000L)
        /** Longer than what the player keeps buffered, which still plays with no connection. */
        const val HEALTHY_MS = 60_000L
        private val NETWORK_ERRORS = setOf(
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        )
        private val IO_ERRORS = 2000..2999
    }
}

/** The HTTP status behind this error, or null when the server didn't refuse anything. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun PlaybackException.httpStatus(): Int? = generateSequence<Throwable>(this) { it.cause }.take(8)
    .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
