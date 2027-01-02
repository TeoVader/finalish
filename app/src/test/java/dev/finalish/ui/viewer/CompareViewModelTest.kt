package dev.finalish.ui.viewer

import androidx.media3.common.Player
import dev.finalish.FinalishApp
import dev.finalish.core.model.Asset
import dev.finalish.core.model.MetadataField
import dev.finalish.testing.ViewModelTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FinalishApp::class)
class CompareViewModelTest : ViewModelTest() {
    private lateinit var vm: CompareViewModel

    @Before fun setUp() {
        vm = CompareViewModel(app, frameio.repository) { PlayerController(app) }
    }

    @Test fun `toggle play when stopped triggers play on both without seeking`() {
        assertFalse(vm.left.isPlaying)
        assertFalse(vm.right.isPlaying)
        vm.onEvent(CompareEvent.TogglePlay)
        assertTrue(vm.state.value.isPlaying)
        assertTrue(vm.left.player.playWhenReady)
        assertTrue(vm.right.player.playWhenReady)
    }

    @Test fun `pause pauses both players and resets speed on both`() {
        vm.left.setPlaybackSpeed(0.9f)
        vm.right.setPlaybackSpeed(1.1f)
        vm.onEvent(CompareEvent.Pause)
        assertEquals(1.0f, vm.left.speed, 0.01f)
        assertEquals(1.0f, vm.right.speed, 0.01f)
        assertFalse(vm.state.value.isPlaying)
        assertFalse(vm.left.player.playWhenReady)
        assertFalse(vm.right.player.playWhenReady)
    }

    @Test fun `switching audio A to B restores audible player speed to 1x and mutes the other`() {
        vm.left.setPlaybackSpeed(1.1f)
        vm.onEvent(CompareEvent.Listen(0))
        assertEquals(0, vm.state.value.listening)
        assertFalse(vm.left.muted)
        assertTrue(vm.right.muted)
        assertEquals(1.0f, vm.left.speed, 0.01f)

        vm.right.setPlaybackSpeed(0.9f)
        vm.onEvent(CompareEvent.Listen(1))
        assertEquals(1, vm.state.value.listening)
        assertTrue(vm.left.muted)
        assertFalse(vm.right.muted)
        assertEquals(1.0f, vm.right.speed, 0.01f)
    }

    @Test fun `adjusting frame and ms offset updates state and reset returns to zero`() {
        vm.onEvent(CompareEvent.AdjustOffsetFrames(24))
        assertEquals(24, vm.state.value.offsetFrames)
        assertEquals(1000L, vm.state.value.offsetMs)

        vm.onEvent(CompareEvent.AdjustOffsetFrames(-12))
        assertEquals(12, vm.state.value.offsetFrames)
        assertEquals(500L, vm.state.value.offsetMs)

        vm.onEvent(CompareEvent.ResetOffset)
        assertEquals(0, vm.state.value.offsetFrames)
        assertEquals(0L, vm.state.value.offsetMs)

        vm.onEvent(CompareEvent.AdjustOffsetMs(-250L))
        assertEquals(-250L, vm.state.value.offsetMs)
    }

    @Test fun `step uses synchronous left positionMs plus offset for right player`() {
        vm.onEvent(CompareEvent.AdjustOffsetFrames(12)) // +500ms at 24fps
        vm.onEvent(CompareEvent.Step(1))
        // 1 frame at 24fps = ceil(41.666) = 42ms; right = 42 + 500 = 542ms.
        assertEquals(42L, vm.left.positionMs)
        assertEquals(542L, vm.right.positionMs)
        assertEquals(42L, vm.timelinePositionMs)
    }

    @Test fun `computeCompareSync enforces both-ready barrier on buffering`() {
        val d1 = computeCompareSync(
            leaderPosMs = 5_000, leaderDurationMs = 20_000, leaderState = Player.STATE_BUFFERING,
            followerPosMs = 5_000, followerDurationMs = 20_000, followerState = Player.STATE_READY,
            signedFollowerOffsetMs = 0L,
        )
        assertEquals(CompareSyncAction.PauseForBuffering, d1.action)

        val d2 = computeCompareSync(
            leaderPosMs = 5_000, leaderDurationMs = 20_000, leaderState = Player.STATE_READY,
            followerPosMs = 5_000, followerDurationMs = 20_000, followerState = Player.STATE_BUFFERING,
            signedFollowerOffsetMs = 0L,
        )
        assertEquals(CompareSyncAction.PauseForBuffering, d2.action)
    }

    @Test fun `computeCompareSync adjusts only follower with offset and allows unequal durations`() {
        // Follower lagging by 100ms relative to target (5000 + 200 = 5200): speed up follower.
        val lag = computeCompareSync(
            leaderPosMs = 5_000, leaderDurationMs = 20_000, leaderState = Player.STATE_READY,
            followerPosMs = 5_100, followerDurationMs = 20_000, followerState = Player.STATE_READY,
            signedFollowerOffsetMs = 200L,
        )
        assertEquals(CompareSyncAction.SpeedUpFollower, lag.action)

        // Follower ahead by 100ms: slow down follower.
        val ahead = computeCompareSync(
            leaderPosMs = 5_000, leaderDurationMs = 20_000, leaderState = Player.STATE_READY,
            followerPosMs = 5_300, followerDurationMs = 20_000, followerState = Player.STATE_READY,
            signedFollowerOffsetMs = 200L,
        )
        assertEquals(CompareSyncAction.SlowDownFollower, ahead.action)

        // Large drift (> 800ms): seek follower to exact target.
        val drift = computeCompareSync(
            leaderPosMs = 5_000, leaderDurationMs = 20_000, leaderState = Player.STATE_READY,
            followerPosMs = 2_000, followerDurationMs = 20_000, followerState = Player.STATE_READY,
            signedFollowerOffsetMs = 500L,
        )
        assertEquals(CompareSyncAction.SeekFollower, drift.action)
        assertEquals(5_500L, drift.seekTargetMs)

        // Shorter follower already ended while leader still has time left: do NOT stop leader.
        val shortFollower = computeCompareSync(
            leaderPosMs = 12_000, leaderDurationMs = 20_000, leaderState = Player.STATE_READY,
            followerPosMs = 10_000, followerDurationMs = 10_000, followerState = Player.STATE_ENDED,
            signedFollowerOffsetMs = 0L,
        )
        assertEquals(CompareSyncAction.FollowerEnded, shortFollower.action)

        // Both ended -> AllEnded.
        val bothEnded = computeCompareSync(
            leaderPosMs = 20_000, leaderDurationMs = 20_000, leaderState = Player.STATE_ENDED,
            followerPosMs = 10_000, followerDurationMs = 10_000, followerState = Player.STATE_ENDED,
            signedFollowerOffsetMs = 0L,
        )
        assertEquals(CompareSyncAction.AllEnded, bothEnded.action)
    }

    @Test fun `maxDuration and mismatchBadge handle unequal durations, fps and resolutions`() {
        assertEquals(30_000L, compareMaxDurationMs(15_000L, 30_000L, offsetMs = 0L))
        assertEquals(32_000L, compareMaxDurationMs(15_000L, 30_000L, offsetMs = -2_000L))
        // Positive offset shortens right's span on A's timeline without adding a dead tail.
        assertEquals(20_000L, compareMaxDurationMs(15_000L, 30_000L, offsetMs = 10_000L))
        assertEquals(15_000L, compareMaxDurationMs(15_000L, 30_000L, offsetMs = 20_000L))

        // Offset clamping within [-leftDur, +rightDur]
        assertEquals(-15_000L, clampCompareOffsetMs(-50_000L, 15_000L, 30_000L))
        assertEquals(30_000L, clampCompareOffsetMs(50_000L, 15_000L, 30_000L))
        assertEquals(5_000L, clampCompareOffsetMs(5_000L, 15_000L, 30_000L))

        fun video(id: String, fps: Double, w: Double, h: Double) = Asset(
            id = id, name = "$id.mp4", mediaType = "video/mp4",
            metadata = listOf(
                MetadataField(name = "Frame Rate", value = JsonPrimitive(fps)),
                MetadataField(name = "Resolution - Width", value = JsonPrimitive(w)),
                MetadataField(name = "Resolution - Height", value = JsonPrimitive(h)),
            ),
        )
        assertNull(compareMismatchBadge(video("a", 24.0, 1920.0, 1080.0), video("b", 24.0, 1920.0, 1080.0)))
        assertEquals("24fps · 25fps", compareMismatchBadge(video("a", 24.0, 1920.0, 1080.0), video("b", 25.0, 1920.0, 1080.0)))
        assertEquals("1080p · 2160p", compareMismatchBadge(video("a", 24.0, 1920.0, 1080.0), video("b", 24.0, 3840.0, 2160.0)))
        assertEquals("24fps · 25fps  |  1080p · 2160p", compareMismatchBadge(video("a", 24.0, 1920.0, 1080.0), video("b", 25.0, 3840.0, 2160.0)))
    }

    @Test fun `computeCompareSync handles STATE_IDLE error states gracefully`() {
        // Both idle -> AllEnded
        assertEquals(
            CompareSyncAction.AllEnded,
            computeCompareSync(
                leaderPosMs = 0, leaderDurationMs = 0, leaderState = Player.STATE_IDLE,
                followerPosMs = 0, followerDurationMs = 0, followerState = Player.STATE_IDLE,
                signedFollowerOffsetMs = 0L,
            ).action,
        )
        // Only leader failed/idle -> let active follower keep advancing (InSync)
        assertEquals(
            CompareSyncAction.InSync,
            computeCompareSync(
                leaderPosMs = 0, leaderDurationMs = 0, leaderState = Player.STATE_IDLE,
                followerPosMs = 3_000, followerDurationMs = 20_000, followerState = Player.STATE_READY,
                signedFollowerOffsetMs = 0L,
            ).action,
        )
        // Only follower failed/idle -> FollowerEnded (don't pause leader)
        assertEquals(
            CompareSyncAction.FollowerEnded,
            computeCompareSync(
                leaderPosMs = 3_000, leaderDurationMs = 20_000, leaderState = Player.STATE_READY,
                followerPosMs = 0, followerDurationMs = 0, followerState = Player.STATE_IDLE,
                signedFollowerOffsetMs = 0L,
            ).action,
        )
    }

    @Test fun `pausing past shorter left clip keeps timeline at right position and negative offset drives A slate first`() {
        // Left ended at 10s, right paused at 15s -> timeline stays at 15s (never jumps back to 10s).
        assertEquals(
            15_000L,
            resolveCompareTimelinePositionMs(
                leftPosMs = 10_000L, leftDurationMs = 10_000L, leftState = Player.STATE_ENDED,
                rightPosMs = 15_000L, rightDurationMs = 20_000L, offsetMs = 0L,
            ),
        )
        // Negative offset (-2000ms): while A is at 500ms (before B starts at 2000ms), A must drive even when B is audible.
        assertTrue(shouldDriveLeftBeforeRightStarts(leftPosMs = 500L, leftState = Player.STATE_READY, offsetMs = -2_000L))
        assertEquals(
            CompareSyncAction.FollowerWaitingBeforeStart,
            computeCompareSync(
                leaderPosMs = 500L, leaderDurationMs = 20_000L, leaderState = Player.STATE_READY,
                followerPosMs = 0L, followerDurationMs = 20_000L, followerState = Player.STATE_READY,
                signedFollowerOffsetMs = -2_000L,
            ).action,
        )
        // Once A reaches 2000ms, B starts and takes over.
        assertFalse(shouldDriveLeftBeforeRightStarts(leftPosMs = 2_000L, leftState = Player.STATE_READY, offsetMs = -2_000L))
    }

    @Test fun `playing from past the shorter clip's end goes on from there`() {
        // Paused at 15 s with A 10 s long: seeking left A on its last frame, READY and not ENDED.
        // Redrawn on a new surface (Wipe/Side by side, rotation), it is 50 ms before.
        for ((state, shortEnd) in listOf(Player.STATE_READY to 10_000L, Player.STATE_BUFFERING to 10_000L, Player.STATE_READY to 9_950L)) {
            assertEquals(
                15_000L,
                resolveCompareTimelinePositionMs(
                    leftPosMs = shortEnd, leftDurationMs = 10_000, leftState = state,
                    rightPosMs = 15_000, rightDurationMs = 20_000, offsetMs = 0L,
                ),
            )
            // The shorter side leads (audible): the longer one is not pulled back to its end.
            val d = computeCompareSync(
                leaderPosMs = shortEnd, leaderDurationMs = 10_000, leaderState = state,
                followerPosMs = 15_000, followerDurationMs = 20_000, followerState = Player.STATE_READY,
                signedFollowerOffsetMs = 0L,
            )
            assertEquals(CompareSyncAction.InSync, d.action)
        }
        // Both on their last frame: over.
        val end = computeCompareSync(
            leaderPosMs = 10_000, leaderDurationMs = 10_000, leaderState = Player.STATE_READY,
            followerPosMs = 20_000, followerDurationMs = 20_000, followerState = Player.STATE_READY,
            signedFollowerOffsetMs = 0L,
        )
        assertEquals(CompareSyncAction.AllEnded, end.action)
        // Same length, a moment before the end: both play their last frames.
        val almost = computeCompareSync(
            leaderPosMs = 9_960, leaderDurationMs = 10_000, leaderState = Player.STATE_READY,
            followerPosMs = 9_950, followerDurationMs = 10_000, followerState = Player.STATE_READY,
            signedFollowerOffsetMs = 0L,
        )
        assertEquals(CompareSyncAction.InSync, almost.action)
    }

    @Test fun `the longer clip plays its last frames when the shorter one is over`() {
        val d = computeCompareSync(
            leaderPosMs = 9_945, leaderDurationMs = 10_000, leaderState = Player.STATE_READY,
            followerPosMs = 5_000, followerDurationMs = 5_000, followerState = Player.STATE_ENDED,
            signedFollowerOffsetMs = 0L,
        )
        assertEquals(CompareSyncAction.FollowerEnded, d.action)
    }
}
