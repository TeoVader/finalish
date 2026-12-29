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

@RunWith(RobolectricTestRunner::class)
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
}
