package dev.finalish.core.transfer

import dev.finalish.R
import dev.finalish.core.model.Asset
import dev.finalish.testing.FakeFrameio
import dev.finalish.testing.ViewModelTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SaveToDeviceTest : ViewModelTest() {
    @Test fun `version stack with headVersion resolves to the head file id`() = runBlocking {
        val head = Asset(id = "head-1", type = "file", name = "Cut_v3.mov")
        val stack = Asset(id = "stack-1", type = "version_stack", name = "Cut", headVersion = head)

        val resolved = resolveDownloadAsset(app, frameio.repository, "acc", stack)

        assertEquals("head-1", resolved.id)
        assertTrue(frameio.calls.isEmpty())
    }

    @Test fun `version stack without headVersion looks up versions and picks the head`() = runBlocking {
        frameio.on(
            "GET accounts/acc/version_stacks/stack-2/children",
            FakeFrameio.page("""{"id":"v2","type":"file","name":"Cut_v2.mov"}"""),
        )
        val stack = Asset(id = "stack-2", type = "version_stack", name = "Cut", headVersion = null)

        val resolved = resolveDownloadAsset(app, frameio.repository, "acc", stack)

        assertEquals("v2", resolved.id)
        assertTrue("GET accounts/acc/version_stacks/stack-2/children" in frameio.calls)
    }

    @Test fun `empty version stack throws a readable error instead of hitting files 404`() = runBlocking {
        frameio.on("GET accounts/acc/version_stacks/stack-empty/children", FakeFrameio.page())
        val stack = Asset(id = "stack-empty", type = "version_stack", name = "EmptyCut", headVersion = null)

        val error = runCatching { resolveDownloadAsset(app, frameio.repository, "acc", stack) }.exceptionOrNull()

        assertEquals(app.getString(R.string.viewer_msg_empty_stack), error?.message)
        assertTrue(frameio.calls.none { "files/stack-empty" in it })
    }

    @Test fun `regular file resolves to itself`() = runBlocking {
        val file = Asset(id = "f1", type = "file", name = "Still.png")

        val resolved = resolveDownloadAsset(app, frameio.repository, "acc", file)

        assertEquals("f1", resolved.id)
    }
}
