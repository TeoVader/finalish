package dev.finalish.core.notify

import dev.finalish.core.data.AppSettings
import dev.finalish.testing.FakeFrameio.Companion.data
import dev.finalish.testing.FakeFrameio.Companion.page
import dev.finalish.testing.ViewModelTest
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ActivityWatchPerformanceTest : ViewModelTest() {

    private fun newWatch(loadAsync: Boolean = false): ActivityWatch {
        File(app.filesDir, "watch.json").delete()
        return ActivityWatch(app, loadAsync = loadAsync)
    }

    @Test fun `ActivityCheck pass makes zero HTTP calls when nothing is watched`() = runBlocking {
        val watch = newWatch()
        val check = ActivityCheck(
            context = app,
            watch = watch,
            repo = frameio.repository,
            api = frameio.api,
            loadSettings = { AppSettings(notifications = true) },
            isSignedIn = { true },
            isForeground = { true },
        )
        check.pass()
        assertEquals(emptyList<String>(), frameio.calls)
    }

    @Test fun `ActivityCheck removes watched file when comments endpoint returns 404`() = runBlocking {
        val watch = newWatch()
        watch.watchFile("acc", "p1", "deleted-file", "Gone.mp4", "2026-01-01T00:00:00Z")
        frameio.on("GET me", data("""{"id":"me","name":"Noa"}"""))
        frameio.on("GET accounts", page("""{"id":"acc","display_name":"Studio"}"""))
        frameio.on("GET accounts/acc/files/deleted-file/comments", """{"errors":[{"detail":"Not found"}]}""", code = 404)

        val check = ActivityCheck(
            context = app,
            watch = watch,
            repo = frameio.repository,
            api = frameio.api,
            loadSettings = { AppSettings(notifications = true, notifyComments = true) },
            isSignedIn = { true },
            isForeground = { true },
        )
        check.pass()

        assertTrue(watch.snapshot().files.isEmpty())
        // Reopening from disk confirms the single end-of-pass flush persisted the removal.
        val reopened = ActivityWatch(app)
        assertTrue(reopened.snapshot().files.isEmpty())
    }

    @Test fun `markFileRead clears unread badge and marks matching ActivityEvents read`() {
        val watch = newWatch()
        watch.update {
            WatchState(
                files = listOf(
                    WatchedFile("f1", "acc", "p1", "Cut.mp4", unread = 3),
                    WatchedFile("f2", "acc", "p1", "Other.mp4", unread = 2),
                ),
                events = listOf(
                    ActivityEvent("e1", ActivityEvent.Kind.Comments, "acc", "p1", "Cut.mp4", fileId = "f1", at = "2026-12-20T10:00:00Z", read = false),
                    ActivityEvent("e2", ActivityEvent.Kind.Mention, "acc", "p1", "Cut.mp4", fileId = "f1", at = "2026-12-20T11:00:00Z", read = false),
                    ActivityEvent("e3", ActivityEvent.Kind.Comments, "acc", "p1", "Other.mp4", fileId = "f2", at = "2026-12-20T12:00:00Z", read = false),
                ),
            )
        }

        watch.markFileRead("f1")

        val snap = watch.snapshot()
        assertEquals(0, snap.files.first { it.fileId == "f1" }.unread)
        assertEquals(2, snap.files.first { it.fileId == "f2" }.unread)
        assertTrue(snap.events.filter { it.fileId == "f1" }.all { it.read })
        assertFalse(snap.events.first { it.fileId == "f2" }.read)
        assertEquals(mapOf("p1" to 2), watch.unreadByProject.value)
    }

    @Test fun `async ActivityWatch loads persisted state and preserves pre-load updates`() = runBlocking {
        val initial = newWatch()
        initial.watchFile("acc", "p1", "disk-file", "Disk.mp4", "2026-12-20T10:00:00Z")
        initial.flushNow()

        val asyncWatch = ActivityWatch(app, loadAsync = true)
        asyncWatch.watchFile("acc", "p1", "mem-file", "Mem.mp4", "2026-12-21T10:00:00Z")
        asyncWatch.awaitLoaded()

        val ids = asyncWatch.recentlyOpened("acc").map { it.fileId }.toSet()
        assertEquals(setOf("disk-file", "mem-file"), ids)
    }

    @Test fun `clearAll during async load prevents watch file resurrection and keeps new session updates`() = runBlocking {
        val initial = newWatch()
        initial.watchFile("acc-old", "p1", "old-file", "Old.mp4", "2026-12-20T10:00:00Z")
        initial.flushNow()
        assertTrue(File(app.filesDir, "watch.json").exists())

        // Sign out immediately after startup while loadFromDisk() is queued, then start a new session.
        val watch = ActivityWatch(app, loadAsync = true)
        watch.clearAll()
        assertFalse(File(app.filesDir, "watch.json").exists())

        watch.watchFile("acc-new", "p2", "new-file", "New.mp4", "2026-12-22T10:00:00Z")
        watch.awaitLoaded()
        watch.flushNow()

        assertTrue(watch.recentlyOpened("acc-old").isEmpty())
        assertEquals(listOf("new-file"), watch.recentlyOpened("acc-new").map { it.fileId })
        val reopened = ActivityWatch(app)
        assertTrue(reopened.recentlyOpened("acc-old").isEmpty())
        assertEquals(listOf("new-file"), reopened.recentlyOpened("acc-new").map { it.fileId })
    }

    @Test fun `ActivityCheck resolves real guest reviewer names via audit log and records commentId`() = runBlocking {
        val watch = newWatch()
        val now = java.time.Instant.now()
        val seenAt = now.minusSeconds(3_600).toString()
        val commentAt = now.minusSeconds(60).toString()
        watch.watchFile("acc", "p1", "f1", "Cut.mp4", seenAt)
        frameio.on("GET me", data("""{"id":"me","name":"Noa"}"""))
        frameio.on("GET accounts", page("""{"id":"acc","display_name":"Studio"}"""))
        frameio.on(
            "GET accounts/acc/files/f1/comments",
            page("""{"id":"c99","text":"Looks sharp","created_at":"$commentAt"}"""),
        )
        frameio.on(
            "GET accounts/acc/audit_logs",
            page("""{"resource_id":"c99","event_type":"comment_created","user":{"name":"Client Marta"}}"""),
        )

        val check = ActivityCheck(
            context = app,
            watch = watch,
            repo = frameio.repository,
            api = frameio.api,
            loadSettings = { AppSettings(notifications = true, notifyComments = true) },
            isSignedIn = { true },
            isForeground = { true },
        )
        check.pass()

        val ev = watch.snapshot().events.single { it.kind == ActivityEvent.Kind.Comments }
        assertEquals(listOf("Client Marta"), ev.actors)
        assertEquals("c99", ev.commentId)
    }

    @Test fun `ActivityCheck always fetches comments directly without extra file call so replies are never missed`() = runBlocking {
        val watch = newWatch()
        val now = java.time.Instant.now()
        val recent = now.minusSeconds(3_600).toString()
        val replyAt = now.minusSeconds(30).toString()
        val updated = now.minusSeconds(1_800).toString()
        // Even with cached commentCount/updatedAt and an existing event (backfill=false), replies must be caught.
        watch.update {
            WatchState(
                files = listOf(
                    WatchedFile("f1", "acc", "p1", "Cut.mp4", seenUntil = recent, commentCount = 1, updatedAt = updated),
                ),
                events = listOf(
                    ActivityEvent("old", ActivityEvent.Kind.UploadReady, "acc", "p1", "Cut.mp4", fileId = "f1", at = recent, read = true),
                ),
            )
        }
        frameio.on("GET me", data("""{"id":"me","name":"Noa"}"""))
        frameio.on("GET accounts", page("""{"id":"acc","display_name":"Studio"}"""))
        frameio.on(
            "GET accounts/acc/files/f1/comments",
            page(
                """{"id":"c1","text":"Root","created_at":"$recent","owner":{"id":"me","name":"Noa"},"replies":[{"id":"r1","text":"New reply","created_at":"$replyAt","owner":{"id":"u2","name":"Sam"}}]}""",
            ),
        )

        val check = ActivityCheck(
            context = app,
            watch = watch,
            repo = frameio.repository,
            api = frameio.api,
            loadSettings = { AppSettings(notifications = true, notifyComments = true) },
            isSignedIn = { true },
            isForeground = { true },
        )
        check.pass()

        assertFalse("Must not make an extra GET file call when awaitingReady=false", "GET accounts/acc/files/f1" in frameio.calls)
        assertTrue("GET accounts/acc/files/f1/comments" in frameio.calls)
        val replyEvent = watch.snapshot().events.single { it.kind == ActivityEvent.Kind.Replies }
        assertEquals(listOf("Sam"), replyEvent.actors)
        assertEquals("r1", replyEvent.commentId)
    }

    @Test fun `ActivityCheck detects new versions added to watched version stack`() = runBlocking {
        val watch = newWatch()
        watch.watchStack("acc", "p1", "st1", "Hero Cut", versionCount = 2)
        frameio.on("GET me", data("""{"id":"me","name":"Noa"}"""))
        frameio.on("GET accounts", page("""{"id":"acc","display_name":"Studio"}"""))
        frameio.on(
            "GET accounts/acc/version_stacks/st1/children",
            page("""{"id":"v3"}""", """{"id":"v2"}""", """{"id":"v1"}"""),
        )

        val check = ActivityCheck(
            context = app,
            watch = watch,
            repo = frameio.repository,
            api = frameio.api,
            loadSettings = { AppSettings(notifications = true, notifyComments = true) },
            isSignedIn = { true },
            isForeground = { true },
        )
        check.pass()

        val ev = watch.snapshot().events.single { it.kind == ActivityEvent.Kind.NewVersion }
        assertEquals("st1", ev.fileId)
        assertEquals(1, ev.count)
        assertEquals(3, watch.snapshot().stacks.single().versionCount)
    }
}
