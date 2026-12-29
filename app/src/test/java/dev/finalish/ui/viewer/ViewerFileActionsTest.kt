package dev.finalish.ui.viewer

import androidx.lifecycle.SavedStateHandle
import dev.finalish.FinalishApp
import dev.finalish.R
import dev.finalish.core.data.SortOrder
import dev.finalish.core.model.Asset
import dev.finalish.testing.FakeFrameio
import dev.finalish.testing.ViewModelTest
import dev.finalish.testing.awaitValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = FinalishApp::class)
class ViewerFileActionsTest : ViewModelTest() {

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
        val session = ViewerSession(app, CoroutineScope(SupervisorJob() + Dispatchers.Main), frameio.repository, player)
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
        val container = FinalishApp.container(app)
        val vm = ViewerViewModel(
            app, SavedStateHandle(), frameio.repository, container.settings,
            container.transfers, container.transferManager, container.activityWatch, OkHttpClient(),
        ) { PlayerController(app) }

        vm.bind("acc", "empty-stack", "version_stack")

        val state = awaitValue(vm.state) { !it.loading }
        assertEquals(app.getString(R.string.viewer_msg_empty_stack), state.error)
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
        val container = FinalishApp.container(app)
        val okVm = ViewerViewModel(
            app, SavedStateHandle(), frameio.repository, container.settings,
            container.transfers, container.transferManager, container.activityWatch, OkHttpClient(),
        ) { PlayerController(app) }

        okVm.bind("acc", "pdf-ok", "file")
        val loadedState = awaitValue(okVm.state) { it.fileLoaded }
        assertTrue(loadedState.fileLoaded)

        // Offline / network error must not mark fileLoaded = true (avoids false "Downloads disabled").
        frameio.offline("GET accounts/acc/files/pdf-offline")
        frameio.on("GET accounts/acc/files/pdf-offline/comments", FakeFrameio.page())
        frameio.on("GET accounts/acc/files/pdf-offline/metadata", FakeFrameio.data("""{"metadata":[]}"""))
        frameio.repository.stash(Asset(id = "pdf-offline", name = "Brief.pdf", mediaType = "application/pdf"))
        val offlineVm = ViewerViewModel(
            app, SavedStateHandle(), frameio.repository, container.settings,
            container.transfers, container.transferManager, container.activityWatch, OkHttpClient(),
        ) { PlayerController(app) }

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
        val session = ViewerSession(app, CoroutineScope(SupervisorJob() + Dispatchers.Main), frameio.repository, player)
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
        val session = ViewerSession(app, CoroutineScope(SupervisorJob() + Dispatchers.Main), frameio.repository, player)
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
}
