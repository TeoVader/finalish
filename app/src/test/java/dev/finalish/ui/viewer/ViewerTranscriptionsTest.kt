package dev.finalish.ui.viewer

import dev.finalish.FinalishApp
import dev.finalish.core.model.Asset
import dev.finalish.testing.FakeFrameio
import dev.finalish.testing.ViewModelTest
import dev.finalish.testing.awaitValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FinalishApp::class)
class ViewerTranscriptionsTest : ViewModelTest() {
    private lateinit var session: ViewerSession
    private lateinit var transcriptions: ViewerTranscriptions

    @Before fun setUp() {
        session = ViewerSession(app, CoroutineScope(SupervisorJob() + Dispatchers.Main), frameio.repository, PlayerController(app))
        session.account = "acc"
        session.state.value = ViewerState(file = Asset(id = "v1", name = "clip.mp4", mediaType = "video/mp4"), loading = false)
        transcriptions = ViewerTranscriptions(session)
    }

    @Test fun loadsTracksTogglesCaptionsSearchesAndSeeks() {
        frameio.on(
            "GET accounts/acc/files/v1/transcriptions",
            FakeFrameio.page(
                """{"id":"t-en","file_id":"v1","display_name":"English (US)","locale":"en-US","source":"generated","status":"success","updated_at":"2026-10-28T10:00:00Z"}""",
                """{"id":"t-it","file_id":"v1","display_name":"Italiano (IT)","locale":"it-IT","source":"upload","status":"success","updated_at":"2026-10-28T10:01:00Z"}""",
            ),
        )
        frameio.on(
            "GET accounts/acc/transcriptions/t-en/download",
            FakeFrameio.data("""{"url":"https://script.frame.io/vtt/en","expires_at":"2099-01-01T00:00:00Z"}"""),
        )
        frameio.on(
            "GET /vtt/en",
            "WEBVTT\n\n00:00:01.000 --> 00:00:04.000\n<v Kai>Café by the sea</v>\n\n00:00:05.000 --> 00:00:08.000\n<v Ines>Lift the shadows</v>\n",
        )

        transcriptions.load("v1")
        val loaded = awaitValue(session.state) { !it.transcript.loading && it.transcript.tracks.size == 2 }
        assertTrue(loaded.transcript.hasReadyTracks)
        assertEquals("t-en", loaded.transcript.selectedTrack?.id)
        assertFalse(loaded.transcript.captionsEnabled)
        assertTrue(loaded.transcript.cues.isEmpty())

        // Enabling captions lazily loads VTT cues.
        transcriptions.toggleCaptions()
        val withCues = awaitValue(session.state) { it.transcript.cues.size == 2 }
        assertTrue(withCues.transcript.captionsEnabled)
        assertEquals("Kai", withCues.transcript.cues[0].speaker)

        // Accent-insensitive search filters cues.
        transcriptions.setQuery("cafe")
        assertEquals(1, session.state.value.transcript.filteredCues.size)
        assertEquals(1000L, session.state.value.transcript.filteredCues.single().startMs)

        // Tapping a cue seeks the player.
        transcriptions.seekToCue(withCues.transcript.cues[1])
        assertEquals(5000L, session.player.positionMs)

        // Disabling captions hides overlay while keeping cues cached.
        transcriptions.toggleCaptions()
        assertFalse(session.state.value.transcript.captionsEnabled)
        assertEquals(2, session.state.value.transcript.cues.size)
    }

    @Test fun generatingTrackSetsIsGenerating() {
        frameio.on(
            "GET accounts/acc/files/v1/transcriptions",
            FakeFrameio.page(
                """{"id":"t-gen","file_id":"v1","display_name":"English (US)","locale":"en-US","source":"generated","status":"started","updated_at":"2026-10-28T10:00:00Z"}""",
            ),
        )

        transcriptions.load("v1")
        val settled = awaitValue(session.state) { !it.transcript.loading && it.transcript.tracks.size == 1 }
        assertTrue(settled.transcript.hasAnyTracks)
        assertFalse(settled.transcript.hasReadyTracks)
        assertTrue(settled.transcript.isGenerating)
    }

    @Test fun staleNonReadySelectionFallsBackToReadyTrackAndEmptyRefreshResetsTab() {
        frameio.on(
            "GET accounts/acc/files/v1/transcriptions",
            FakeFrameio.page(
                """{"id":"t-gen","file_id":"v1","display_name":"English (US)","locale":"en-US","source":"generated","status":"started","updated_at":"2026-10-28T10:00:00Z"}""",
            ),
        )
        transcriptions.load("v1")
        val generating = awaitValue(session.state) { !it.transcript.loading && it.transcript.tracks.size == 1 }
        assertEquals("t-gen", generating.transcript.selectedTrackId)

        // Refresh now returns the old generating track alongside a ready track: must pick the ready one.
        frameio.on(
            "GET accounts/acc/files/v1/transcriptions",
            FakeFrameio.page(
                """{"id":"t-gen","file_id":"v1","display_name":"English (US)","locale":"en-US","source":"generated","status":"started","updated_at":"2026-10-28T10:00:00Z"}""",
                """{"id":"t-ready","file_id":"v1","display_name":"Italiano (IT)","locale":"it-IT","source":"upload","status":"success","updated_at":"2026-10-28T10:05:00Z"}""",
            ),
        )
        transcriptions.refresh()
        val withReady = awaitValue(session.state) { !it.transcript.loading && it.transcript.tracks.size == 2 }
        assertEquals("t-ready", withReady.transcript.selectedTrackId)
        assertEquals("t-ready", withReady.transcript.selectedTrack?.id)

        // Switch to Transcript tab, then refresh with empty tracks: must reset back to Comments.
        session.state.value = session.state.value.copy(tab = PanelTab.Transcript)
        frameio.on("GET accounts/acc/files/v1/transcriptions", FakeFrameio.page())
        transcriptions.refresh()
        val empty = awaitValue(session.state) { !it.transcript.loading && it.transcript.tracks.isEmpty() }
        assertEquals(PanelTab.Comments, empty.tab)
    }

    @Test fun exportIsBlockedWhenFileDownloadsAreDisabled() {
        frameio.on(
            "GET accounts/acc/files/v1/transcriptions",
            FakeFrameio.page(
                """{"id":"t-en","file_id":"v1","display_name":"English (US)","locale":"en-US","source":"generated","status":"success","updated_at":"2026-10-28T10:00:00Z"}""",
            ),
        )
        // Asset has no original download link (downloads disabled on file).
        session.state.value = ViewerState(
            file = Asset(id = "v1", name = "clip.mp4", mediaType = "video/mp4", mediaLinks = null),
            loading = false,
            access = dev.finalish.core.model.FileAccess.Full,
        )
        transcriptions.load("v1")
        awaitValue(session.state) { !it.transcript.loading && it.transcript.hasReadyTracks }

        val callsBefore = frameio.calls.size
        transcriptions.export(TranscriptExportFormat.Srt)
        assertEquals(callsBefore, frameio.calls.size)
        assertFalse(session.state.value.transcript.exporting)
    }
}
