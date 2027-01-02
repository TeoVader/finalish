package dev.finalish.ui.viewer

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackRecoveryTest {
    private var now = 0L
    private val recovery = PlaybackRecovery { now }
    private val offline = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
    private val refused = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS

    @Test fun `no connection never lowers the quality`() {
        val steps = List(PlaybackRecovery.NETWORK_DELAYS_MS.size + 2) { recovery.onError(offline) }
        assertEquals(PlaybackRecovery.NETWORK_DELAYS_MS.map { RecoveryStep.Refresh(it) } + List(2) { RecoveryStep.GiveUp }, steps)
    }

    @Test fun `a refused link is refreshed once`() {
        assertEquals(RecoveryStep.Refresh(0), recovery.onError(refused))
        assertEquals(RecoveryStep.StepDown, recovery.onError(refused))
    }

    @Test fun `a server in trouble is waited for, like no connection`() {
        assertEquals(RecoveryStep.Refresh(1_000), recovery.onError(refused, httpStatus = 503))
        assertEquals(RecoveryStep.Refresh(3_000), recovery.onError(refused, httpStatus = 429))
        assertEquals(RecoveryStep.Refresh(0), recovery.onError(refused, httpStatus = 403))
    }

    @Test fun `a decoder error steps down at once`() {
        assertEquals(RecoveryStep.StepDown, recovery.onError(PlaybackException.ERROR_CODE_DECODING_FAILED))
        assertEquals(RecoveryStep.StepDown, recovery.onError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED))
    }

    @Test fun `attempts start again only after a minute of good playback`() {
        recovery.onError(refused)
        recovery.onReady()
        now += 59_000
        assertEquals(RecoveryStep.StepDown, recovery.onError(refused))
        recovery.onReady()
        now += 30_000
        recovery.onReady() // Ready again after a seek: still the same good stretch.
        now += 30_000
        assertEquals(RecoveryStep.Refresh(0), recovery.onError(refused))
        // Time without playing doesn't count.
        now += 120_000
        assertEquals(RecoveryStep.StepDown, recovery.onError(refused))
    }
}
