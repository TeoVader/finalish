package dev.finalish.ui.viewer

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import dev.finalish.FinalishApp
import dev.finalish.R
import dev.finalish.core.data.FrameioRepository
import dev.finalish.core.data.SortOrder
import dev.finalish.core.model.Asset
import dev.finalish.testing.FakeFrameio
import dev.finalish.testing.ViewModelTest
import dev.finalish.testing.awaitValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Only notes what it is given: ExoPlayer insists on the main thread, where the test's coroutines may not be. */
private open class RecordingPlayer(app: android.app.Application) : PlayerController(app) {
    @Volatile private var uri: String? = null
    override val loadedUri: String? get() = uri
    override fun load(uri: String, startMs: Long, autoplay: Boolean) { this.uri = uri }
    override fun reload(uri: String, positionMs: Long, play: Boolean) { this.uri = uri }
    override val playWhenReady: Boolean get() = false
    override fun pause() = Unit
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = FinalishApp::class)
class ViewerFileActionsTest : ViewModelTest() {
    private val vmStore = ViewModelStore()
    private val vmJobs = mutableListOf<Job>()

    private fun newViewModel(
        repo: FrameioRepository = frameio.repository,
        settings: dev.finalish.core.data.SettingsStore = FinalishApp.container(app).settings,
        player: () -> PlayerController = { PlayerController(app) },
    ): ViewerViewModel {
        val container = FinalishApp.container(app)
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = ViewerViewModel(
                app, SavedStateHandle(), repo, settings,
                container.transfers, container.transferManager, container.activityWatch, OkHttpClient(),
                player,
            ) as T
        }
        val vm = ViewModelProvider(vmStore, factory).get("vm-${vmJobs.size}", ViewerViewModel::class.java)
        vm.viewModelScope.coroutineContext[Job]?.let { vmJobs += it }
        return vm
    }

    private fun newSessionScope(): CoroutineScope {
        val job = SupervisorJob()
        vmJobs += job
        return CoroutineScope(job + Dispatchers.Main)
    }

    @After fun tearDownViewModels() {
        vmStore.clear()
        runBlocking { vmJobs.forEach { it.cancelAndJoin() } }
        vmJobs.clear()
    }

    @Test fun `rename invalidates parent folder cache and preserves stack name`() = runBlocking {
        frameio.on(
            "GET accounts/acc/folders/folder1/children",
            FakeFrameio.page("""{"id":"stack1","type":"version_stack","name":"OldStack","parent_id":"folder1"}"""),
        )
        frameio.on("GET accounts/acc/version_stacks/stack1", FakeFrameio.data("""{"id":"stack1","type":"version_stack","parent_id":"folder1"}"""))
        frameio.on("PATCH accounts/acc/version_stacks/stack1", FakeFrameio.data("""{"id":"stack1","type":"version_stack","name":"NewStack"}"""))

        // Populate folder cache first.
        frameio.repository.children("acc", "folder1", SortOrder.NameAsc).collect {}
        assertTrue(frameio.repository.cachedChildren("acc", "folder1", SortOrder.NameAsc) != null)

        val player = PlayerController(app)
        val session = ViewerSession(app, newSessionScope(), frameio.repository, player)
        session.account = "acc"
        session.boundId = "stack1"
        session.boundType = "version_stack"
        session.state.value = ViewerState(
            file = Asset(id = "v2", name = "Cut_v2.mov", parentId = "stack1"),
            stackName = "OldStack",
            loading = false,
        )
        val actions = ViewerFileActions(session, FinalishApp.container(app).transferManager)

        actions.rename("NewStack")

        assertEquals("NewStack", session.state.value.stackName)
        assertEquals("NewStack", session.state.value.displayName)
        assertEquals("Cut_v2.mov", session.state.value.file?.name)
        assertNull(frameio.repository.cachedChildren("acc", "folder1", SortOrder.NameAsc))
    }

    @Test fun `empty version stack sets readable error message in ViewerViewModel`() {
        frameio.on("GET me", FakeFrameio.data("""{"id":"u1","name":"Tester"}"""))
        frameio.on("GET accounts/acc/version_stacks/empty-stack/children", FakeFrameio.page())
        val vm = newViewModel()

        vm.bind("acc", "empty-stack", "version_stack")

        val state = awaitValue(vm.state) { !it.loading }
        assertEquals(app.getString(R.string.viewer_msg_empty_stack), state.error)
    }

    @Test fun `deep linked comment arriving from cache before file loads seeks paused at startMs`() {
        val asyncFrameio = FakeFrameio(
            app.cacheDir.resolve("test-api-cache-async").apply { deleteRecursively() },
            async = true,
        )
        val commentsSelected = java.util.concurrent.CountDownLatch(1)
        val latched = java.util.concurrent.atomic.AtomicBoolean(false)
        val loads = java.util.Collections.synchronizedList(mutableListOf<Triple<String, Long, Boolean>>())
        var watchJob: kotlinx.coroutines.Job? = null
        try {
            // Pre-seed comments cache so comments arrive immediately before repo.file() completes.
            runBlocking {
                asyncFrameio.repository.storeComments(
                    "acc",
                    "vid1",
                    listOf(
                        dev.finalish.core.model.Comment(
                            id = "c99",
                            text = "Check this frame",
                            fileId = "vid1",
                            timestamp = kotlinx.serialization.json.JsonPrimitive(48),
                        ),
                    ),
                )
            }
            asyncFrameio.on("GET me", FakeFrameio.data("""{"id":"u1","name":"Tester"}"""))
            asyncFrameio.on("GET accounts/acc/files/vid1/comments", FakeFrameio.page("""{"id":"c99","text":"Check this frame","file_id":"vid1","timestamp":48}"""))
            asyncFrameio.on(
                "GET accounts/acc/files/vid1",
                FakeFrameio.data(
                    """{"id":"vid1","type":"file","name":"Cut.mp4","media_type":"video/mp4","project_id":"p1","media_links":{"high_quality":{"url":"https://example.com/hq.mp4"}}}""",
                ),
            )
            asyncFrameio.on("GET accounts/acc/files/vid1/metadata", FakeFrameio.data("""{"metadata":[]}"""))

            val fakePlayer = object : PlayerController(app) {
                @Volatile private var uri: String? = null
                override val loadedUri: String? get() = uri
                override fun load(uri: String, startMs: Long, autoplay: Boolean) {
                    this.uri = uri
                    loads += Triple(uri, startMs, autoplay)
                }
                override fun pause() = Unit
                override fun seekTo(ms: Long) { positionMs = ms }
            }
            val vm = newViewModel(repo = asyncFrameio.repository) { fakePlayer }

            // Hold GET file on an OkHttp worker thread until the cached comment has been matched
            // while player.loadedUri == null (never blocking the test thread).
            watchJob = testScope.launch {
                vm.state.collect { if (it.selectedCommentId == "c99") commentsSelected.countDown() }
            }
            asyncFrameio.duringCall = { route ->
                if (route == "GET accounts/acc/files/vid1") {
                    latched.set(commentsSelected.await(2, java.util.concurrent.TimeUnit.SECONDS))
                }
            }

            vm.bind("acc", "vid1", "file", initialCommentId = "c99")

            awaitValue(vm.state) { it.selectedCommentId == "c99" && it.fileLoaded }
            assertTrue("Expected cached comment to be selected before GET file released", latched.get())
            assertEquals(listOf(Triple("https://example.com/hq.mp4", 2_000L, false)), loads.toList())
        } finally {
            watchJob?.cancel()
            asyncFrameio.duringCall = null
            tearDownViewModels()
            asyncFrameio.shutdown()
        }
    }

    @Test fun `deep linked comment waits for fresh network response when stale cache lacks target comment`() {
        // Stale cache has only an older comment c1 (not the newly notified c99).
        runBlocking {
            frameio.repository.storeComments(
                "acc",
                "vid2",
                listOf(
                    dev.finalish.core.model.Comment(
                        id = "c1",
                        text = "Older comment",
                        fileId = "vid2",
                        timestamp = kotlinx.serialization.json.JsonPrimitive(12),
                    ),
                ),
            )
        }
        frameio.on("GET me", FakeFrameio.data("""{"id":"u1","name":"Tester"}"""))
        frameio.on(
            "GET accounts/acc/files/vid2/comments",
            FakeFrameio.page(
                """{"id":"c1","text":"Older comment","file_id":"vid2","timestamp":12}""",
                """{"id":"c99","text":"Fresh notification comment","file_id":"vid2","timestamp":72}""",
            ),
        )
        frameio.on(
            "GET accounts/acc/files/vid2",
            FakeFrameio.data(
                """{"id":"vid2","type":"file","name":"Cut2.mp4","media_type":"video/mp4","project_id":"p1","media_links":{"high_quality":{"url":"https://example.com/hq2.mp4"}}}""",
            ),
        )
        frameio.on("GET accounts/acc/files/vid2/metadata", FakeFrameio.data("""{"metadata":[]}"""))

        val loads = java.util.Collections.synchronizedList(mutableListOf<Triple<String, Long, Boolean>>())
        val seeks = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val jumpedToTarget = java.util.concurrent.CountDownLatch(1)
        val fakePlayer = object : PlayerController(app) {
            @Volatile private var uri: String? = null
            override val loadedUri: String? get() = uri
            override fun load(uri: String, startMs: Long, autoplay: Boolean) {
                this.uri = uri
                loads += Triple(uri, startMs, autoplay)
                if (startMs == 3_000L && !autoplay) jumpedToTarget.countDown()
            }
            override fun pause() = Unit
            override fun seekTo(ms: Long) {
                positionMs = ms
                seeks += ms
                if (ms == 3_000L) jumpedToTarget.countDown()
            }
        }
        val vm = newViewModel { fakePlayer }

        vm.bind("acc", "vid2", "file", initialCommentId = "c99")

        val settled = awaitValue(vm.state) { it.selectedCommentId == "c99" && !it.commentsRefreshing && it.fileLoaded }
        assertEquals("c99", settled.selectedCommentId)
        assertTrue(
            "Expected jump to 3000ms (frame 72 @ 24fps), loads=${loads.toList()} seeks=${seeks.toList()}",
            jumpedToTarget.await(2, java.util.concurrent.TimeUnit.SECONDS),
        )
        assertTrue(loads.isNotEmpty())
    }

    @Test fun `PlayerController persists muted state across toggles`() {
        val player = PlayerController(app)
        assertFalse(player.muted)
        player.setVolume(true)
        assertTrue(player.muted)
        player.setVolume(false)
        assertFalse(player.muted)
    }

    @Test fun `fileLoaded is true only after a fresh error-free file response`() {
        frameio.on("GET me", FakeFrameio.data("""{"id":"u1","name":"Tester"}"""))
        frameio.on("GET accounts/acc/files/pdf-ok", FakeFrameio.data("""{"id":"pdf-ok","type":"file","name":"Brief.pdf","media_type":"application/pdf"}"""))
        frameio.on("GET accounts/acc/files/pdf-ok/comments", FakeFrameio.page())
        frameio.on("GET accounts/acc/files/pdf-ok/metadata", FakeFrameio.data("""{"metadata":[]}"""))
        val okVm = newViewModel()

        okVm.bind("acc", "pdf-ok", "file")
        val loadedState = awaitValue(okVm.state) { it.fileLoaded }
        assertTrue(loadedState.fileLoaded)

        // Offline / network error must not mark fileLoaded = true (avoids false "Downloads disabled").
        frameio.offline("GET accounts/acc/files/pdf-offline")
        frameio.on("GET accounts/acc/files/pdf-offline/comments", FakeFrameio.page())
        frameio.on("GET accounts/acc/files/pdf-offline/metadata", FakeFrameio.data("""{"metadata":[]}"""))
        frameio.repository.stash(Asset(id = "pdf-offline", name = "Brief.pdf", mediaType = "application/pdf"))
        val offlineVm = newViewModel()

        offlineVm.bind("acc", "pdf-offline", "file")
        val offlineState = awaitValue(offlineVm.state) { !it.loading }
        assertFalse(offlineState.fileLoaded)
    }

    @Test fun `displayFrameSize corrects anamorphic PAR and 90-degree rotation`() {
        // 2x anamorphic 1920x1080 -> 3840x1080
        assertEquals(3840 to 1080, displayFrameSize(1920, 1080, pixelWidthHeightRatio = 2.0f, rotationDegrees = 0))
        // 0.5x vertical squeeze -> 1920x2160
        assertEquals(1920 to 2160, displayFrameSize(1920, 1080, pixelWidthHeightRatio = 0.5f, rotationDegrees = 0))
        // 90-degree portrait rotation swaps display dimensions
        assertEquals(1080 to 1920, displayFrameSize(1920, 1080, pixelWidthHeightRatio = 1.0f, rotationDegrees = 90))
        assertEquals(1080 to 1920, displayFrameSize(1920, 1080, pixelWidthHeightRatio = 1.0f, rotationDegrees = 270))
        assertEquals(1920 to 1080, displayFrameSize(1920, 1080, pixelWidthHeightRatio = 1.0f, rotationDegrees = 180))
        assertNull(displayFrameSize(0, 1080))
    }

    @Test fun `burnAnnotationsOntoBitmap draws shapes onto a mutable copy without mutating source`() {
        val src = android.graphics.Bitmap.createBitmap(100, 100, android.graphics.Bitmap.Config.ARGB_8888)
        src.eraseColor(android.graphics.Color.BLACK)
        val shape = Shape(
            tool = DrawTool.Line,
            color = androidx.compose.ui.graphics.Color.Red,
            size = 40f,
            points = listOf(androidx.compose.ui.geometry.Offset(0.1f, 0.5f), androidx.compose.ui.geometry.Offset(0.9f, 0.5f)),
        )
        val burned = burnAnnotationsOntoBitmap(src, listOf(shape), listOf(androidx.compose.ui.geometry.Offset(0.5f, 0.5f)))
        assertEquals(100, burned.width)
        assertEquals(100, burned.height)
        // Center pixel was painted over black, while source remains untouched.
        assertEquals(android.graphics.Color.BLACK, src.getPixel(50, 50))
        assertTrue(burned.getPixel(50, 50) != android.graphics.Color.BLACK)
    }

    @Test fun `ViewerSession fps prioritizes master metadata over transcoded proxy fps`() {
        val player = PlayerController(app)
        val session = ViewerSession(app, newSessionScope(), frameio.repository, player)
        session.state.value = ViewerState(
            file = Asset(
                id = "v1", name = "Master.mov", mediaType = "video/quicktime",
                metadata = listOf(
                    dev.finalish.core.model.MetadataField(name = "Frame Rate", value = kotlinx.serialization.json.JsonPrimitive(23.976)),
                    dev.finalish.core.model.MetadataField(name = "Start Time", value = kotlinx.serialization.json.JsonPrimitive("01:00:00:00")),
                ),
            ),
        )
        assertEquals(23.976, session.fps(), 0.001)
        assertEquals(86_400L, session.startTimecodeFrame())
    }

    @Test fun `placeholderExtensionBadge identifies ProRes and raw extensions`() {
        val proRes = Asset(
            id = "1", name = "Cut.mov", mediaType = "video/quicktime",
            metadata = listOf(dev.finalish.core.model.MetadataField(name = "Video Codec", value = kotlinx.serialization.json.JsonPrimitive("Apple ProRes 422 HQ"))),
        )
        assertEquals("PRORES", dev.finalish.ui.components.placeholderExtensionBadge(proRes))
        assertEquals("BRAW", dev.finalish.ui.components.placeholderExtensionBadge(Asset("2", name = "A001.braw")))
        assertEquals("R3D", dev.finalish.ui.components.placeholderExtensionBadge(Asset("3", name = "A002.R3D")))
        assertEquals("PSD", dev.finalish.ui.components.placeholderExtensionBadge(Asset("4", name = "Poster.psd")))
        assertEquals("WAV", dev.finalish.ui.components.placeholderExtensionBadge(Asset("5", name = "Boom.wav")))
        assertNull(dev.finalish.ui.components.placeholderExtensionBadge(Asset("6", type = "folder", name = "Day 1.raw")))
    }

    @Test fun `downloadStill pauses player before requireDownload network call`() {
        val player = PlayerController(app)
        player.play()
        assertTrue(player.player.playWhenReady)
        val session = ViewerSession(app, newSessionScope(), frameio.repository, player)
        session.account = "acc"
        session.state.value = ViewerState(
            file = Asset(id = "v1", name = "Clip.mp4", mediaType = "video/mp4"),
            access = dev.finalish.core.model.FileAccess(download = false),
        )
        val actions = ViewerFileActions(session, FinalishApp.container(app).transferManager)
        actions.downloadStill()
        // Player must already be paused synchronously before requireDownload fails/runs.
        assertFalse(player.player.playWhenReady)
    }

    @Test fun `transcoding ProRes or H264 video stays Preparing and never marks unplayableFormat`() {
        frameio.on("GET me", FakeFrameio.data("""{"id":"u1","name":"Tester"}"""))
        frameio.on(
            "GET accounts/acc/files/prores-transcoding",
            FakeFrameio.data(
                """{"id":"prores-transcoding","type":"file","name":"Master.mov","media_type":"video/quicktime","status":"transcoding","media_links":{"original":{"download_url":"https://assets.frame.io/orig/master.mov"}}}""",
            ),
        )
        frameio.on("GET accounts/acc/files/prores-transcoding/comments", FakeFrameio.page())
        frameio.on("GET accounts/acc/files/prores-transcoding/metadata", FakeFrameio.data("""{"metadata":[]}"""))

        val transcodingVm = newViewModel()

        transcodingVm.bind("acc", "prores-transcoding", "file")
        val preparingState = awaitValue(transcodingVm.state) { it.preparing }
        assertTrue(preparingState.preparing)
        assertFalse(preparingState.unplayableFormat)
        assertFalse(preparingState.mediaUnavailable)

        // Once transcoding finishes without proxies, ProRes original becomes unplayableFormat.
        frameio.on(
            "GET accounts/acc/files/prores-done",
            FakeFrameio.data(
                """{"id":"prores-done","type":"file","name":"Master.mov","media_type":"video/quicktime","status":"transcoded","media_links":{"original":{"download_url":"https://assets.frame.io/orig/master.mov"}}}""",
            ),
        )
        frameio.on("GET accounts/acc/files/prores-done/comments", FakeFrameio.page())
        frameio.on(
            "GET accounts/acc/files/prores-done/metadata",
            FakeFrameio.data("""{"metadata":[{"field_definition_id":"vc","field_definition_name":"Video Codec","value":"Apple ProRes 422 HQ"}]}"""),
        )
        val doneVm = newViewModel()

        doneVm.bind("acc", "prores-done", "file")
        val unplayableState = awaitValue(doneVm.state) { it.unplayableFormat }
        assertTrue(unplayableState.unplayableFormat)
        assertFalse(unplayableState.preparing)
    }

    @Test fun `a video with only its original and no codec metadata is played, a known cinema codec is not`() {
        // Not Auto, which never streams originals on mobile data (the test's network).
        val settings = dev.finalish.core.data.SettingsStore(
            app, testScope,
            androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(scope = testScope) {
                app.filesDir.resolve("viewer-settings-${java.util.UUID.randomUUID()}.preferences_pb")
            },
        )
        runBlocking { settings.updateNow { it.copy(quality = dev.finalish.core.data.PlaybackQuality.P1080) } }
        frameio.on("GET me", FakeFrameio.data("""{"id":"u1","name":"Tester"}"""))
        fun open(id: String, metadata: String): ViewerViewModel {
            frameio.on(
                "GET accounts/acc/files/$id",
                FakeFrameio.data(
                    """{"id":"$id","type":"file","name":"Clip.mov","media_type":"video/quicktime","status":"transcoded","media_links":{"original":{"inline_url":"https://assets.frame.io/orig/$id.mov"}},"metadata":[$metadata]}""",
                ),
            )
            frameio.on("GET accounts/acc/files/$id/comments", FakeFrameio.page())
            frameio.on("GET accounts/acc/files/$id/metadata", FakeFrameio.data("""{"metadata":[$metadata]}"""))
            return newViewModel(settings = settings) { RecordingPlayer(app) }.also { it.bind("acc", id, "file") }
        }

        val unknown = open("no-codec", "")
        awaitValue(unknown.state) { it.fileLoaded }
        assertEquals("https://assets.frame.io/orig/no-codec.mov", unknown.player.loadedUri)
        assertFalse(unknown.state.value.unplayableFormat)

        // The player found no picture it can decode in it (only sound, no error): the card says so.
        unknown.player.onNoPicture!!.invoke()
        assertTrue(unknown.state.value.unplayableFormat)

        val proRes = open("prores", """{"field_definition_id":"vc","field_definition_name":"Video Codec","value":"Apple ProRes 422 HQ"}""")
        awaitValue(proRes.state) { it.unplayableFormat }
        assertNull(proRes.player.loadedUri)
    }

    /** A viewer playing v1 at 1080p. */
    private fun playingViewer(): ViewerViewModel {
        frameio.on("GET me", FakeFrameio.data("""{"id":"u1","name":"Tester"}"""))
        frameio.on("GET accounts/acc/files/v1/comments", FakeFrameio.page())
        frameio.on("GET accounts/acc/files/v1/metadata", FakeFrameio.data("""{"metadata":[]}"""))
        signed("1")
        val settings = dev.finalish.core.data.SettingsStore(
            app, testScope,
            androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(scope = testScope) {
                app.filesDir.resolve("viewer-settings-${java.util.UUID.randomUUID()}.preferences_pb")
            },
        )
        runBlocking { settings.updateNow { it.copy(quality = dev.finalish.core.data.PlaybackQuality.P1080) } }
        val vm = newViewModel(settings = settings) { RecordingPlayer(app) }
        vm.bind("acc", "v1", "file")
        awaitValue(vm.state) { it.fileLoaded }
        assertEquals(link(1080, "1"), vm.player.loadedUri)
        return vm
    }

    private fun link(height: Int, signature: String) = "https://assets.frame.io/encode/v1/h264_$height.mp4?Signature=$signature"

    /** The file from now on, with new link signatures, as every read of it gives. */
    private fun signed(signature: String) = frameio.on(
        "GET accounts/acc/files/v1",
        FakeFrameio.data(
            """{"id":"v1","type":"file","name":"Clip.mp4","media_type":"video/mp4","status":"transcoded","media_links":{"high_quality":{"url":"${link(1080, signature)}"},"efficient":{"url":"${link(360, signature)}"}}}""",
        ),
    )

    private fun ViewerViewModel.fail(code: Int): Boolean =
        player.onError!!.invoke(player.loadedUri, androidx.media3.common.PlaybackException("test", null, code))

    @Test fun `an expired link or a lost connection keeps the quality, with a fresh link`() {
        val vm = playingViewer()
        signed("2")
        vm.fail(androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        assertEquals(link(1080, "2"), vm.player.loadedUri)

        signed("3")
        // Still shown as an error while it waits before trying again.
        assertFalse(vm.fail(androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertEquals(link(1080, "2"), vm.player.loadedUri)
        mainScheduler.advanceUntilIdle()
        assertEquals(link(1080, "3"), vm.player.loadedUri)
        assertEquals(RenditionSource.HighQuality, vm.activeRendition()?.source)
    }

    @Test fun `picking a quality while it waits for the connection doesn't end the recovery`() {
        val vm = playingViewer()
        signed("2")
        vm.fail(androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        // Resolves to the rendition already loaded.
        vm.setQuality(dev.finalish.core.data.PlaybackQuality.P1080)
        mainScheduler.advanceTimeBy(100) // Before the first attempt's second is over.
        assertEquals(link(1080, "2"), vm.player.loadedUri)
    }

    @Test fun `Play after the attempts are over tries again`() {
        val vm = playingViewer()
        repeat(PlaybackRecovery.NETWORK_DELAYS_MS.size + 1) {
            vm.fail(androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        }
        signed("2")
        vm.player.onRetry!!.invoke()
        assertEquals(link(1080, "2"), vm.player.loadedUri)
    }

    @Test fun `a rendition that doesn't decode is replaced, and stays so after a refresh`() {
        val vm = playingViewer()
        assertTrue(vm.fail(androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED))
        assertEquals(link(360, "1"), vm.player.loadedUri)
        // The quality menu shows what plays, not what the setting asks for.
        assertEquals(RenditionSource.Efficient, vm.activeRendition()?.source)

        signed("2")
        vm.fail(androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        assertEquals(link(360, "2"), vm.player.loadedUri)
    }

    @Test fun `a rendition the server keeps refusing is replaced`() {
        val vm = playingViewer()
        signed("2")
        vm.fail(androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        assertEquals(link(1080, "2"), vm.player.loadedUri)
        assertTrue(vm.fail(androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        assertEquals(link(360, "2"), vm.player.loadedUri)
    }

    @Test fun `pickHigherResStillUrl compares by cacheKey across rotated signatures`() {
        val asset = Asset(
            id = "v1", name = "Clip.mp4", mediaType = "video/mp4",
            mediaLinks = dev.finalish.core.model.MediaLinks(
                original = dev.finalish.core.model.MediaLink(inlineUrl = "https://assets.frame.io/encode/v1/orig.mp4?Signature=fresh"),
                highQuality = dev.finalish.core.model.MediaLink(url = "https://assets.frame.io/encode/v1/h264_1080.mp4?Signature=fresh"),
                efficient = dev.finalish.core.model.MediaLink(url = "https://assets.frame.io/encode/v1/h264_360.mp4?Signature=fresh"),
            ),
        )
        // Playing the same HQ rendition with an older signature -> no redundant fetch!
        assertNull(
            pickHigherResStillUrl(
                asset,
                currentUri = "https://assets.frame.io/encode/v1/h264_1080.mp4?Signature=old",
                originalPlayable = false,
            ),
        )
        // Playing 360p -> fetches HQ.
        assertEquals(
            "https://assets.frame.io/encode/v1/h264_1080.mp4?Signature=fresh",
            pickHigherResStillUrl(
                asset,
                currentUri = "https://assets.frame.io/encode/v1/h264_360.mp4?Signature=old",
                originalPlayable = false,
            ),
        )
        // Playing HQ when Original is hardware-playable -> fetches Original; same Original with old sig -> null.
        assertEquals(
            "https://assets.frame.io/encode/v1/orig.mp4?Signature=fresh",
            pickHigherResStillUrl(
                asset,
                currentUri = "https://assets.frame.io/encode/v1/h264_1080.mp4?Signature=old",
                originalPlayable = true,
            ),
        )
        assertNull(
            pickHigherResStillUrl(
                asset,
                currentUri = "https://assets.frame.io/encode/v1/orig.mp4?Signature=old",
                originalPlayable = true,
            ),
        )
    }

    @Test fun `sourceTimecode preserves explicit NDF vs DF flag on 29_97 clips`() {
        val ndfClip = Asset(
            id = "v1", name = "A.mov", mediaType = "video/quicktime",
            metadata = listOf(dev.finalish.core.model.MetadataField(name = "Start Time", value = kotlinx.serialization.json.JsonPrimitive("01:00:00:00"))),
        )
        val tcNdf = ndfClip.sourceTimecode(29.97)
        assertEquals(108_000L, tcNdf.startFrame)
        assertEquals(false, tcNdf.dropFrame)
        assertEquals("01:00:00:00", formatTime(0L, 29.97, dev.finalish.core.data.TimeFormat.SourceTimecode, tcNdf.startFrame, tcNdf.dropFrame))

        val dfClip = Asset(
            id = "v2", name = "B.mov", mediaType = "video/quicktime",
            metadata = listOf(dev.finalish.core.model.MetadataField(name = "Start Time", value = kotlinx.serialization.json.JsonPrimitive("01:00:00;00"))),
        )
        val tcDf = dfClip.sourceTimecode(29.97)
        assertEquals(107_892L, tcDf.startFrame)
        assertEquals(true, tcDf.dropFrame)
        assertEquals("01:00:00;00", formatTime(0L, 29.97, dev.finalish.core.data.TimeFormat.SourceTimecode, tcDf.startFrame, tcDf.dropFrame))
    }

    @Test fun `reorderVersion reloads full paginated versionsNow when response has more pages`() = runBlocking {
        frameio.on(
            "PATCH accounts/acc/version_stacks/st1/versions",
            """{"data":[{"id":"v3","name":"V3.mov"}],"links":{"next":"/v4/accounts/acc/version_stacks/st1/versions?after=cur2"}}""",
        )
        frameio.on(
            "GET accounts/acc/version_stacks/st1/children",
            FakeFrameio.page("""{"id":"v3","name":"V3.mov"}""", """{"id":"v2","name":"V2.mov"}""", """{"id":"v1","name":"V1.mov"}"""),
        )

        val reordered = frameio.repository.reorderVersion("acc", "st1", "v3", above = "v2")
        assertEquals(listOf("v3", "v2", "v1"), reordered.map { it.id })
        assertTrue("GET accounts/acc/version_stacks/st1/children" in frameio.calls)
    }
}
