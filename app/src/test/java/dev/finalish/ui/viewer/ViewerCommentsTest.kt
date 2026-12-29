package dev.finalish.ui.viewer

import androidx.lifecycle.SavedStateHandle
import dev.finalish.FinalishApp
import dev.finalish.core.data.AppSettings
import dev.finalish.core.model.Asset
import dev.finalish.core.transfer.TransferStore
import dev.finalish.testing.FakeFrameio
import dev.finalish.testing.ViewModelTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FinalishApp::class)
class ViewerCommentsTest : ViewModelTest() {
    private lateinit var session: ViewerSession
    private lateinit var transfers: TransferStore
    private lateinit var comments: ViewerComments

    private val create = "POST accounts/acc/files/f1/comments"
    private val delete = "DELETE accounts/acc/comments/c1"

    @Before fun setUp() {
        session = ViewerSession(app, CoroutineScope(SupervisorJob() + Dispatchers.Main), frameio.repository, PlayerController(app))
        session.account = "acc"
        session.state.value = ViewerState(file = Asset(id = "f1", name = "still.jpg", mediaType = "image/jpeg"), loading = false)
        // The app's own stores: a second SettingsStore would open the same DataStore file twice.
        val container = FinalishApp.container(app)
        transfers = container.transfers
        comments = ViewerComments(
            session, SavedStateHandle(), MutableStateFlow(AppSettings()), transfers,
            container.transferManager, container.activityWatch, OkHttpClient(),
        )
    }

    /** Sends "Looks good" and, while it's on its way, deletes it from the list as the Delete action does. */
    private fun sendThenDeleteWhileSending() {
        frameio.duringCall = { route ->
            if (route == create) {
                frameio.duringCall = null
                val sending = session.state.value.comments.single()
                assertTrue(sending.pending)
                comments.deleteComment(sending)
            }
        }
        comments.setText("Looks good")
        comments.send()
    }

    @Test fun `a comment deleted while sending is deleted again once Frame io creates it`() {
        frameio.on(create, FakeFrameio.data("""{"id":"c1","text":"Looks good","file_id":"f1"}"""))
        frameio.on(delete, "", code = 204)

        sendThenDeleteWhileSending()

        assertEquals(listOf(create, delete), frameio.calls)
        assertTrue(session.state.value.comments.isEmpty())
        assertTrue(transfers.pendingComments.value.isEmpty())
    }

    @Test fun `a comment deleted while sending offline is not queued for later`() {
        frameio.offline(create)

        sendThenDeleteWhileSending()

        assertEquals(listOf(create), frameio.calls)
        assertTrue(session.state.value.comments.isEmpty())
        assertTrue(transfers.pendingComments.value.isEmpty())
    }

    @Test fun `a comment that cannot be deleted again after sending reports the error`() {
        frameio.on(create, FakeFrameio.data("""{"id":"c1","text":"Looks good","file_id":"f1"}"""))
        frameio.on(delete, """{"errors":[{"detail":"Server error"}]}""", code = 500)
        val messages = record(session.messages)

        sendThenDeleteWhileSending()

        assertEquals(listOf(create, delete), frameio.calls.take(2))
        assertEquals(1, messages.value.size)
    }

    @Test fun `a comment that is not deleted is still created and kept`() {
        frameio.on(create, FakeFrameio.data("""{"id":"c1","text":"Looks good","file_id":"f1"}"""))

        comments.setText("Looks good")
        comments.send()

        assertEquals(listOf(create), frameio.calls)
        assertEquals(listOf("c1"), session.state.value.comments.map { it.id })
    }

    @Test fun `switching file while a comment is in flight does not overwrite selection or new file cache`() {
        frameio.on(create, FakeFrameio.data("""{"id":"c1","text":"Looks good","file_id":"f1"}"""))
        frameio.duringCall = { route ->
            if (route == create) {
                frameio.duringCall = null
                session.state.value = ViewerState(
                    file = Asset(id = "f2", name = "other.jpg", mediaType = "image/jpeg"),
                    comments = emptyList(),
                    selectedCommentId = null,
                    loading = false,
                )
            }
        }

        comments.setText("Looks good")
        comments.send()

        assertEquals("f2", session.state.value.file?.id)
        org.junit.Assert.assertNull(session.state.value.selectedCommentId)
        assertTrue(session.state.value.comments.isEmpty())
    }

    @Test fun `drawing undo, redo and clear maintain shape history cleanly`() {
        val s1 = Shape(DrawTool.Pen, androidx.compose.ui.graphics.Color.Red, 8f, listOf(androidx.compose.ui.geometry.Offset(0.1f, 0.1f)))
        val s2 = Shape(DrawTool.Rect, androidx.compose.ui.graphics.Color.Blue, 8f, listOf(androidx.compose.ui.geometry.Offset(0.2f, 0.2f), androidx.compose.ui.geometry.Offset(0.5f, 0.5f)))

        comments.addShape(s1)
        comments.addShape(s2)
        assertEquals(listOf(s1, s2), comments.composer.value.shapes)
        assertTrue(comments.composer.value.redoShapes.isEmpty())

        comments.undoShape()
        assertEquals(listOf(s1), comments.composer.value.shapes)
        assertEquals(listOf(s2), comments.composer.value.redoShapes)

        comments.redoShape()
        assertEquals(listOf(s1, s2), comments.composer.value.shapes)
        assertTrue(comments.composer.value.redoShapes.isEmpty())

        comments.undoShape()
        comments.clearShapes()
        assertTrue(comments.composer.value.shapes.isEmpty())
        assertTrue(comments.composer.value.redoShapes.isEmpty())
    }
}
