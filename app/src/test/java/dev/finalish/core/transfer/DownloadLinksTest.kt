package dev.finalish.core.transfer

import dev.finalish.testing.FakeFrameio.Companion.data
import dev.finalish.testing.ViewModelTest
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException

/** A folder download skips only files Frame.io refuses: a server error must never look like one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DownloadLinksTest : ViewModelTest() {
    private val bulk = "POST accounts/acc/files/bulk_get"
    private val items = listOf("f1", "f2", "f3").map { PlannedDownload(it, "Shoot/$it.mov", 10) }
    private val error = """{"errors":[{"detail":"Unavailable"}]}"""

    private fun file(id: String) = """{"id":"$id","type":"file","name":"$id.mov","media_links":{"original":{"download_url":"https://s3/$id"}}}"""
    private fun links() = DownloadLinks(frameio.repository, "acc")

    /** What each item ends up as; the class of the error when the batch can't be read. */
    private fun all(links: DownloadLinks = links()): List<Any> = runBlocking {
        items.indices.map { i -> runCatching { links.linkFor(items, i) }.getOrElse { it.javaClass } }
    }

    @Test fun `one request gives the links of the whole batch`() {
        frameio.on(bulk, """{"data":[${items.joinToString(",") { """{"id":"${it.fileId}","status":200,"file":${file(it.fileId)}}""" }}]}""")
        assertEquals(items.map { DownloadLink.Ready("https://s3/${it.fileId}") }, all())
        assertEquals(listOf(bulk), frameio.calls)
    }

    @Test fun `an outage skips no file`() {
        frameio.on(bulk, error, code = 503)
        items.forEach { frameio.on("GET accounts/acc/files/${it.fileId}", error, code = 503) }
        assertEquals(List(3) { LinksUnavailableException::class.java }, all())
    }

    @Test fun `a server error on the last file alone does not skip it`() {
        frameio.on("GET accounts/acc/files/f3", error, code = 500)
        val thrown = runCatching { runBlocking { links().linkFor(items, 2) } }.exceptionOrNull()
        assertTrue("$thrown", thrown is LinksUnavailableException)
    }

    @Test fun `rate limiting and an ended session skip no file`() {
        for (code in listOf(401, 429)) {
            frameio.on(bulk, error, code = code)
            // The last file is asked for on its own.
            frameio.on("GET accounts/acc/files/f3", error, code = code)
            assertEquals(List(3) { HttpException::class.java }, all())
        }
    }

    @Test fun `in a mixed answer, refused files are skipped and server errors are failures`() {
        frameio.on(
            bulk,
            """{"data":[{"id":"f1","status":200,"file":${file("f1")}},{"id":"f2","status":404},{"id":"f3","status":503}]}""",
        )
        assertEquals(listOf(DownloadLink.Ready("https://s3/f1"), DownloadLink.Unavailable, DownloadLink.Failed), all())
    }

    @Test fun `a file with downloads off is skipped`() {
        frameio.on(bulk, error, code = 403)
        frameio.on("GET accounts/acc/files/f1", data(file("f1")))
        frameio.on("GET accounts/acc/files/f2", error, code = 403)
        frameio.on("GET accounts/acc/files/f3", data("""{"id":"f3","type":"file","name":"f3.mov"}"""))
        assertEquals(listOf(DownloadLink.Ready("https://s3/f1"), DownloadLink.Unavailable, DownloadLink.Unavailable), all())
    }

    @Test fun `offline always waits, server errors and a token not renewed a few times`() {
        val outage = LinksUnavailableException("503")
        assertTrue(DownloadLinks.retryLater(IOException("offline"), serverErrors = 50))
        assertTrue(DownloadLinks.retryLater(outage, serverErrors = 4))
        assertFalse(DownloadLinks.retryLater(outage, serverErrors = 5))
        frameio.on(bulk, error, code = 401)
        val unauthorized = runCatching { runBlocking { links().linkFor(items, 0) } }.exceptionOrNull()!!
        assertTrue(DownloadLinks.retryLater(unauthorized, serverErrors = 4))
        assertFalse(DownloadLinks.retryLater(unauthorized, serverErrors = 5))
        assertFalse(DownloadLinks.retryLater(IllegalStateException(), serverErrors = 0))
    }

    @Test fun `a postponed file goes after the others, and progress starts the count of errors again`() {
        val job = FolderDownloadJob("acc", "Shoot", items, allowMetered = true, next = 1, serverErrors = 3)
        val postponed = job.postponeNext()
        assertEquals(listOf("f1", "f3", "f2"), postponed.items.map { it.fileId })
        assertEquals(1, postponed.next)
        assertEquals(3, postponed.serverErrors)
        assertEquals(2 to 0, postponed.settleNext().let { it.next to it.serverErrors })
    }
}
