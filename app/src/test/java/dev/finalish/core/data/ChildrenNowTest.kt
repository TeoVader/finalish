package dev.finalish.core.data

import dev.finalish.core.network.MAX_PAGES
import dev.finalish.core.network.Network
import dev.finalish.core.network.PageCapException
import dev.finalish.core.network.userMessage
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChildrenNowTest {
    /** A folder listing of [pages] pages of one file each, each page pointing to the next. */
    private fun repo(pages: Int): FrameioRepository {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val n = req.url.queryParameter("after")?.removePrefix("c")?.toInt() ?: 0
            val next = if (n + 1 < pages) "\"/v4/accounts/acc/folders/f/children?after=c${n + 1}\"" else "null"
            val body = """{"data":[{"id":"file$n","type":"file","name":"f$n.mov"}],"links":{"next":$next}}"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        return FrameioRepository(Network.api(client), JsonCache(Files.createTempDirectory("children-now").toFile()))
    }

    @Test fun `a folder listed in full returns every item`() = runBlocking {
        assertEquals(MAX_PAGES, repo(MAX_PAGES).childrenNow("acc", "f").size)
    }

    @Test fun `a folder beyond the page cap is an error, not a short list`() {
        val e = assertThrows(PageCapException::class.java) {
            runBlocking { repo(MAX_PAGES + 1).childrenNow("acc", "f") }
        }
        assertEquals(MAX_PAGES, e.items)
        assertTrue(e.userMessage(), e.userMessage().contains("too many items"))
    }
}
