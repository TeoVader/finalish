package dev.finalish.core.data

import androidx.core.net.toUri
import dev.finalish.core.data.FrameLinks.Parsed
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class FrameLinksTest {
    private fun parse(path: String) = FrameLinks.parse(path.split('/').filter { it.isNotEmpty() })

    @Test
    fun `handles only https links on Frame io hosts`() {
        assertTrue(FrameLinks.handles("https://next.frame.io/project/p1/view/f1".toUri()))
        assertTrue(FrameLinks.handles("https://app.frame.io/project/p1/view/f1".toUri()))
        assertTrue(FrameLinks.handles("https://f.io/abc123".toUri()))
        assertFalse(FrameLinks.handles("http://next.frame.io/project/p1/view/f1".toUri()))
        assertFalse(FrameLinks.handles("http://app.frame.io/project/p1/view/f1".toUri()))
        assertFalse(FrameLinks.handles("http://f.io/abc123".toUri()))
        assertFalse(FrameLinks.handles("https://evil.example/project/p1".toUri()))
    }

    @Test
    fun `file view link`() {
        assertEquals(Parsed.View("f1"), parse("/project/p1/view/f1"))
        assertEquals(Parsed.View("f1", commentId = "c9"), parse("/project/p1/view/f1/c9"))
    }

    @Test
    fun `parses comment_id, fragment comment, and timestamp query params`() {
        assertEquals(
            Parsed.View("f1", commentId = "c42", timeMs = 83_000L),
            FrameLinks.parse("https://next.frame.io/project/p1/view/f1?comment_id=c42&t=1m23s".toUri()),
        )
        assertEquals(
            Parsed.View("f1", commentId = "c7", timeMs = 12_500L),
            FrameLinks.parse("https://app.frame.io/project/p1/view/f1?t=12.5#comment-c7".toUri()),
        )
        assertEquals(
            Parsed.View("f1", commentId = "c9", timeMs = 90_000L),
            FrameLinks.parse("https://next.frame.io/project/p1/view/f1/c9?t=01:30".toUri()),
        )
        assertEquals(
            Parsed.ProjectShares("p1", "sh9"),
            FrameLinks.parse("https://next.frame.io/project/p1/shares/sh9".toUri()),
        )
    }

    @Test
    fun `expand follows up to 3 HTTPS redirects on f io and blocks HTTP downgrade`() = kotlinx.coroutines.runBlocking {
        val redirects = mapOf(
            "https://f.io/hop1" to "https://f.io/hop2",
            "https://f.io/hop2" to "https://f.io/hop3",
            "https://f.io/hop3" to "https://next.frame.io/share/sh1",
            "https://f.io/downgrade" to "http://next.frame.io/share/sh1",
        )
        val http = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val loc = redirects[url]
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(if (loc != null) 302 else 200)
                    .message("OK")
                    .apply { if (loc != null) header("Location", loc) }
                    .body(okhttp3.ResponseBody.Companion.let { "".toResponseBody() })
                    .build()
            }
            .build()

        assertEquals("https://next.frame.io/share/sh1", FrameLinks.expand("https://f.io/hop1", http))
        assertEquals("https://f.io/downgrade", FrameLinks.expand("https://f.io/downgrade", http))
    }

    @Test
    fun `resolve supports app frame io, multi-account fallback and multi-asset shareId`() = kotlinx.coroutines.runBlocking {
        val dir = java.io.File.createTempFile("links", "cache").apply { delete(); mkdirs() }
        try {
            val fake = dev.finalish.testing.FakeFrameio(dir)
            val http = okhttp3.OkHttpClient()

            // View link missing in acc1 (404), present in acc2.
            fake.on("GET accounts/acc2/files/f99", dev.finalish.testing.FakeFrameio.data("""{"id":"f99","type":"file","name":"Cut.mp4"}"""))
            val viewTarget = FrameLinks.resolve(
                "https://app.frame.io/project/p2/view/f99?comment_id=c5&t=45",
                account = "acc1", repo = fake.repository, http = http, others = listOf("acc2"),
            )
            assertEquals(
                LinkTarget.InAccount("acc2", LinkTarget.File("f99", "file", commentId = "c5", timeMs = 45_000L)),
                viewTarget,
            )

            // InProject link missing in acc1, present in acc2.
            fake.on("GET accounts/acc2/projects/p2", dev.finalish.testing.FakeFrameio.data("""{"id":"p2","name":"Second","root_folder_id":"root2"}"""))
            val projTarget = FrameLinks.resolve(
                "https://next.frame.io/project/p2",
                account = "acc1", repo = fake.repository, http = http, others = listOf("acc2"),
            )
            assertEquals(
                LinkTarget.InAccount("acc2", LinkTarget.Project("p2", "root2", "Second")),
                projTarget,
            )

            // Multi-asset share link returns Shares with shareId populated.
            fake.on(
                "GET accounts/acc1/shares/sh7/assets",
                dev.finalish.testing.FakeFrameio.page(
                    """{"id":"a1","type":"file","name":"A.mp4","project_id":"p1"}""",
                    """{"id":"a2","type":"file","name":"B.mp4","project_id":"p1"}""",
                ),
            )
            fake.on("GET accounts/acc1/projects/p1", dev.finalish.testing.FakeFrameio.data("""{"id":"p1","name":"Main","root_folder_id":"r1"}"""))
            val shareTarget = FrameLinks.resolve(
                "https://next.frame.io/share/sh7",
                account = "acc1", repo = fake.repository, http = http,
            )
            assertEquals(
                LinkTarget.FromShare("https://next.frame.io/share/sh7", LinkTarget.Shares("p1", "Main", shareId = "sh7")),
                shareTarget,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `project and folder links`() {
        assertEquals(Parsed.InProject("p1", null), parse("/project/p1"))
        assertEquals(Parsed.InProject("p1", "d1"), parse("/project/p1/d1"))
    }

    @Test
    fun `share link`() {
        assertEquals(Parsed.ShareLink("s1"), parse("/share/s1"))
    }

    @Test
    fun `anything else`() {
        assertEquals(Parsed.Other, parse("/"))
        assertEquals(Parsed.Other, parse("/project"))
        assertEquals(Parsed.Other, parse("/share"))
        assertEquals(Parsed.Other, parse("/settings/account"))
    }
}
