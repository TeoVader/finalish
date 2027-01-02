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

    private val tracksRoute = "GET accounts/acc/files/v1/transcriptions"
    private val english = """{"id":"t-en","file_id":"v1","display_name":"English (US)","locale":"en-US","source":"generated","status":"success","updated_at":"2026-10-28T10:00:00Z"}"""
    private val italian = """{"id":"t-it","file_id":"v1","display_name":"Italiano (IT)","locale":"it-IT","source":"upload","status":"success","updated_at":"2026-10-28T10:01:00Z"}"""
    private val unavailable = """{"errors":[{"detail":"Unavailable"}]}"""

    @Test fun aFirstLoadWithoutConnectionIsTriedAgainWhenTheFileIsReadAgain() {
        frameio.offline(tracksRoute)
        transcriptions.load("v1")
        awaitValue(session.state) { !it.transcript.loading }

        // The viewer calls load() again with the fresh copy of the same file.
        frameio.on(tracksRoute, FakeFrameio.page(english))
        transcriptions.load("v1")
        assertEquals("t-en", awaitValue(session.state) { !it.transcript.loading }.transcript.selectedTrackId)
    }

    /** Moves the virtual clock on until [done] (Retrofit throws from a real thread, so not at once). */
    private fun advanceUntil(done: () -> Boolean) {
        val limit = System.nanoTime() + 5_000_000_000
        while (!done() && System.nanoTime() < limit) {
            mainScheduler.advanceUntilIdle()
            Thread.sleep(5)
        }
        assertTrue(done())
    }

    private fun trackReads() = synchronized(frameio.calls) { frameio.calls.count { it == tracksRoute } }

    @Test fun aFailedFirstLoadIsTriedAgainByItself() {
        frameio.on(tracksRoute, unavailable, code = 503)
        transcriptions.load("v1")
        awaitValue(session.state) { !it.transcript.loading }
        assertEquals(1, trackReads())

        frameio.on(tracksRoute, FakeFrameio.page(english))
        advanceUntil { session.state.value.transcript.selectedTrackId == "t-en" }
        assertEquals(2, trackReads())
    }

    @Test fun retriesEndAndARefusalIsNotRetried() {
        transcriptions = ViewerTranscriptions(session, retryDelaysMs = listOf(1, 1))
        frameio.on(tracksRoute, unavailable, code = 503)
        transcriptions.load("v1")
        advanceUntil { trackReads() == 3 }
        Thread.sleep(100)
        mainScheduler.advanceUntilIdle()
        assertEquals(3, trackReads())

        frameio.on(tracksRoute, unavailable, code = 403)
        transcriptions.refresh()
        awaitValue(session.state) { !it.transcript.loading }
        Thread.sleep(100)
        mainScheduler.advanceUntilIdle()
        assertEquals(4, trackReads())

        // The viewer reads the file, and calls load(), every few seconds while it is being prepared.
        transcriptions.load("v1")
        Thread.sleep(100)
        mainScheduler.advanceUntilIdle()
        assertEquals(4, trackReads())
    }

    @Test fun readingTheFileAgainDoesNotRestartTheWaitAfterAServerError() {
        frameio.on(tracksRoute, unavailable, code = 503)
        transcriptions.load("v1")
        awaitValue(session.state) { !it.transcript.loading }

        transcriptions.load("v1")
        Thread.sleep(100)
        mainScheduler.runCurrent()
        assertEquals(1, trackReads())
    }

    @Test fun captionsThatCannotBeLoadedSayWhyAndTurnOff() {
        frameio.on(tracksRoute, FakeFrameio.page(english))
        transcriptions.load("v1")
        awaitValue(session.state) { it.transcript.hasReadyTracks }
        val messages = record(session.messages)

        frameio.on("GET accounts/acc/transcriptions/t-en/download", unavailable, code = 403)
        transcriptions.toggleCaptions()
        val failed = awaitValue(session.state) { it.transcript.cuesError != null }.transcript
        assertFalse(failed.captionsEnabled)
        assertEquals(listOf(failed.cuesError), awaitValue(messages) { it.isNotEmpty() })
    }

    @Test fun aTranslationIsDroppedWhenItsTrackIsGone() {
        frameio.on(tracksRoute, FakeFrameio.page(english, italian))
        transcriptions.load("v1")
        awaitValue(session.state) { it.transcript.tracks.size == 2 }
        transcriptions.selectLocale("it-IT")

        frameio.on(tracksRoute, FakeFrameio.page(italian))
        transcriptions.refresh()
        val t = awaitValue(session.state) { !it.transcript.loading && it.transcript.tracks.size == 1 }.transcript
        assertEquals("t-it", t.selectedTrackId)
        assertEquals(null, t.selectedLocale)
    }

    @Test fun anOddLocaleStaysInsideTheExportedFileName() = kotlinx.coroutines.runBlocking {
        val intent = prepareTranscriptExportIntent(app, "clip.mp4", "_../en/US", TranscriptExportFormat.Srt, "1")
        @Suppress("DEPRECATION")
        val send = intent.getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)!!
        assertEquals("clip_.._en_US.srt", send.getStringExtra(android.content.Intent.EXTRA_SUBJECT))
    }

    @Test fun aLongFileNameKeepsTheLanguageInTheExport() = kotlinx.coroutines.runBlocking {
        val intent = prepareTranscriptExportIntent(app, "x".repeat(300) + ".mp4", "_en-US", TranscriptExportFormat.Srt, "1")
        @Suppress("DEPRECATION")
        val send = intent.getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)!!
        assertEquals("x".repeat(114) + "_en-US.srt", send.getStringExtra(android.content.Intent.EXTRA_SUBJECT))
    }
}
