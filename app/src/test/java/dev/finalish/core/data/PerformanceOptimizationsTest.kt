package dev.finalish.core.data

import dev.finalish.core.model.Asset
import dev.finalish.core.model.Project
import dev.finalish.core.transfer.TransferState
import dev.finalish.core.transfer.TransferStore
import dev.finalish.core.transfer.UploadItem
import dev.finalish.testing.FakeFrameio.Companion.data
import dev.finalish.testing.FakeFrameio.Companion.page
import dev.finalish.testing.ViewModelTest
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PerformanceOptimizationsTest : ViewModelTest() {

    private val valid = "https://example.com/thumb.jpg?Expires=4102444800&Signature=ok"
    private val fullRes = "https://example.com/full.jpg?Expires=4102444800&Signature=big"

    @Test fun `single-flight coalesces concurrent me, accounts, folderPreview, versionCount and shareCover calls`() = runBlocking {
        frameio.on("GET me", data("""{"id":"u1","name":"Noa"}"""))
        frameio.on("GET accounts", page("""{"id":"acc","display_name":"Studio"}"""))
        frameio.on(
            "GET accounts/acc/folders/f1/children",
            page("""{"id":"a1","type":"file","name":"photo.jpg","media_links":{"thumbnail":{"url":"$valid"}}}"""),
        )
        frameio.on(
            "GET accounts/acc/version_stacks/vs1/children",
            page("""{"id":"v1","type":"file"}""", """{"id":"v2","type":"file"}"""),
        )
        frameio.on(
            "GET accounts/acc/shares/sh1/assets",
            page("""{"id":"a1","type":"file","name":"cut.mov","media_links":{"thumbnail":{"url":"$valid"}}}"""),
        )

        suspend fun <T> runConcurrent(call: suspend () -> T): List<T> {
            val enter = CountDownLatch(1)
            val joined = CountDownLatch(4)
            val release = CountDownLatch(1)
            frameio.repository.onSingleFlightEnter = { joined.countDown() }
            frameio.duringCall = {
                enter.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
            val tasks = List(4) { async(Dispatchers.IO) { call() } }
            try {
                assertTrue(enter.await(2, TimeUnit.SECONDS))
                assertTrue(joined.await(2, TimeUnit.SECONDS))
            } finally {
                release.countDown()
            }
            return tasks.awaitAll()
        }

        try {
            // me() single-flight
            val mes = runConcurrent { frameio.repository.me() }
            assertEquals(List(4) { "u1" }, mes.map { it.id })
            assertEquals(1, frameio.calls.count { it == "GET me" })

            // accounts() single-flight
            val accs = runConcurrent { frameio.repository.accounts() }
            assertEquals(4, accs.size)
            assertEquals(1, frameio.calls.count { it == "GET accounts" })

            // folderPreview() single-flight
            val folder = Asset(id = "f1", type = "folder", updatedAt = "2026-01-01T00:00:00Z")
            val previews = runConcurrent { frameio.repository.folderPreview("acc", folder) }
            assertEquals(4, previews.filterNotNull().size)
            assertEquals(1, frameio.calls.count { it == "GET accounts/acc/folders/f1/children" })

            // versionCount() single-flight
            val stack = Asset(id = "vs1", type = "version_stack", updatedAt = "2026-01-01T00:00:00Z")
            val counts = runConcurrent { frameio.repository.versionCount("acc", stack) }
            assertEquals(List(4) { 2 }, counts)
            assertEquals(1, frameio.calls.count { it == "GET accounts/acc/version_stacks/vs1/children" })

            // shareCover() single-flight
            val covers = runConcurrent { frameio.repository.shareCover("acc", "sh1") }
            assertEquals(List(4) { valid }, covers)
            assertEquals(1, frameio.calls.count { it == "GET accounts/acc/shares/sh1/assets" })
        } finally {
            frameio.duringCall = null
            frameio.repository.onSingleFlightEnter = null
        }
    }

    @Test fun `folderPreview selects thumbnail over full-resolution high_quality image`() = runBlocking {
        frameio.on(
            "GET accounts/acc/folders/f1/children",
            page(
                """{"id":"img1","type":"file","name":"still.jpg","media_type":"image/jpeg","media_links":{"thumbnail":{"url":"$valid"},"high_quality":{"url":"$fullRes"}}}""",
            ),
        )
        val folder = Asset(id = "f1", type = "folder", updatedAt = "2026-01-01T00:00:00Z")
        val preview = frameio.repository.folderPreview("acc", folder)!!
        assertEquals(listOf(valid), preview.thumbnails.map { it.url })
    }

    @Test fun `projectCover fetches root folder only once when falling back to subfolders`() = runBlocking {
        frameio.on(
            "GET accounts/acc/folders/root/children",
            page(
                """{"id":"sub1","type":"folder","name":"Day 1","updated_at":"2026-01-01T00:00:00Z"}""",
                """{"id":"sub2","type":"folder","name":"Day 2","updated_at":"2026-01-01T00:00:00Z"}""",
            ),
        )
        frameio.on(
            "GET accounts/acc/folders/sub1/children",
            page("""{"id":"a1","type":"file","name":"a.mp4","media_links":{"thumbnail":{"url":"$valid"}}}"""),
        )
        frameio.on(
            "GET accounts/acc/folders/sub2/children",
            page("""{"id":"a2","type":"file","name":"b.mp4","media_links":{"thumbnail":{"url":"$valid"}}}"""),
        )
        val project = Project(id = "p1", rootFolderId = "root", updatedAt = "2026-01-01T00:00:00Z")
        val cover = frameio.repository.projectCover("acc", project)
        assertEquals(2, cover.thumbnails.size)
        assertEquals(1, frameio.calls.count { it == "GET accounts/acc/folders/root/children" })
    }

    @Test fun `JsonCache updates memory immediately and handles invalidate without stale reads`() = runBlocking {
        val dir = File(app.cacheDir, "json-cache-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val cache = JsonCache(dir)
            cache.put("k1", String.serializer(), "v1")
            assertEquals("v1", cache.peek<String>("k1"))
            assertEquals("v1", cache.get("k1", String.serializer()))

            cache.invalidate("k1")
            assertNull(cache.peek<String>("k1"))
            // Even before async disk delete completes, get() must not return stale disk data.
            assertNull(cache.get("k1", String.serializer()))

            // A fresh put immediately after invalidate must survive the earlier async delete.
            cache.put("k1", String.serializer(), "v2")
            assertEquals("v2", cache.peek<String>("k1"))
            assertEquals("v2", cache.get("k1", String.serializer()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `TransferStore async load and batch addUploads preserve items`() = runBlocking {
        val dir = File(app.cacheDir, "transfer-store-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val savedLatch = CountDownLatch(1)
            val writerStore = TransferStore(dir)
            writerStore.onSaved = { if (it.name == "uploads.json") savedLatch.countDown() }
            val batch = listOf(
                UploadItem("u1", "a", "f", "Folder", "content://1", "a.mp4", "video/mp4", 100, state = TransferState.Queued),
                UploadItem("u2", "a", "f", "Folder", "content://2", "b.mp4", "video/mp4", 200, state = TransferState.Done),
            )
            writerStore.addUploads(batch)
            assertEquals(2, writerStore.uploads.value.size)
            assertTrue(savedLatch.await(5, TimeUnit.SECONDS))

            val asyncStore = TransferStore(dir, loadAsync = true)
            asyncStore.awaitLoaded()
            assertEquals(2, asyncStore.uploads.value.size)
            assertNotNull(asyncStore.upload("u1"))
            assertNotNull(asyncStore.upload("u2"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `JsonCache invalidate during in-flight put does not resurrect stale entry`() = runBlocking {
        val dir = File(app.cacheDir, "json-cache-race-inv-${System.nanoTime()}").apply { mkdirs() }
        try {
            val cache = JsonCache(dir)
            val invalidated = AtomicBoolean(false)
            cache.onBeforeDiskCommit = {
                if (invalidated.compareAndSet(false, true)) {
                    cache.invalidate("k1")
                }
            }
            cache.put("k1", String.serializer(), "stale")
            assertTrue(invalidated.get())
            assertNull(cache.peek<String>("k1"))
            assertNull(cache.get("k1", String.serializer()))
            // Reopen from disk to prove the stale .tmp was discarded instead of renamed.
            assertNull(JsonCache(dir).get("k1", String.serializer()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `JsonCache clear during in-flight put never resurrects pre-signout data`() = runBlocking {
        val dir = File(app.cacheDir, "json-cache-race-clear-${System.nanoTime()}").apply { mkdirs() }
        try {
            val cache = JsonCache(dir)
            val cleared = AtomicBoolean(false)
            cache.onBeforeDiskCommit = {
                if (cleared.compareAndSet(false, true)) {
                    cache.clear()
                }
            }
            cache.put("k1", String.serializer(), "secret")
            assertTrue(cleared.get())
            assertNull(cache.peek<String>("k1"))
            assertNull(cache.get("k1", String.serializer()))
            assertEquals(0L, cache.sizeBytes())
            assertNull(JsonCache(dir).get("k1", String.serializer()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `singleFlight retries cleanly when clearCache cancels in-flight deferred for active caller`() = runBlocking {
        frameio.on("GET me", data("""{"id":"u1","name":"Noa"}"""))
        val enteredFirst = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val firstCall = AtomicBoolean(true)
        frameio.duringCall = {
            if (firstCall.compareAndSet(true, false)) {
                enteredFirst.countDown()
                releaseFirst.await(2, TimeUnit.SECONDS)
            }
        }

        val caller = async(Dispatchers.IO) { frameio.repository.me() }
        assertTrue(enteredFirst.await(2, TimeUnit.SECONDS))
        // Simulate Settings -> Clear cache while caller is awaiting the shared Deferred.
        frameio.repository.clearCache()
        releaseFirst.countDown()

        val me = caller.await()
        assertEquals("u1", me.id)
        assertEquals(2, frameio.calls.count { it == "GET me" })
    }

    @Test fun `singleFlight respects caller cancellation`() = runBlocking {
        frameio.on("GET me", data("""{"id":"u1","name":"Noa"}"""))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        frameio.duringCall = {
            entered.countDown()
            release.await(2, TimeUnit.SECONDS)
        }

        val job = launch(Dispatchers.IO) { frameio.repository.me() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        job.cancelAndJoin()
        release.countDown()

        assertTrue(job.isCancelled)
        assertEquals(1, frameio.calls.count { it == "GET me" })
    }

    /** A finished flight must not answer the next caller: a refresh right after it would get the old response. */
    @Test fun `singleFlight never leaves a finished result for a later call`() = runBlocking(Dispatchers.Default) {
        frameio.on("GET accounts", page("""{"id":"acc","display_name":"Studio"}"""))
        val leftovers = AtomicInteger()
        frameio.repository.onSingleFlightEnter = { key ->
            val flight = frameio.repository.inFlight[key]
            if (flight != null) {
                // Look at the map the instant the flight finishes, as a caller on another thread could.
                while (!flight.isCompleted) Thread.onSpinWait()
                if (frameio.repository.inFlight[key] === flight) leftovers.incrementAndGet()
            }
        }
        repeat(5_000) { frameio.repository.accounts() }
        assertEquals(0, leftovers.get())
    }
}
