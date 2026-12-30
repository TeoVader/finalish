package dev.finalish.core.data

import dev.finalish.core.model.User
import dev.finalish.core.network.AppJson
import dev.finalish.core.network.FrameioApi
import dev.finalish.testing.FakeFrameio.Companion.data
import dev.finalish.testing.FakeFrameio.Companion.page
import dev.finalish.testing.ViewModelTest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class V4EndpointsTest : ViewModelTest() {

    // ---- Remove Share Reviewers --------------------------------------------

    @Test fun `removeShareReviewer sends only user_ids when user id is present`() = runBlocking {
        frameio.on("DELETE accounts/acc/shares/sh1/reviewers", "", code = 204)

        frameio.repository.removeShareReviewer(
            "acc",
            "sh1",
            User(id = "u-1", email = "a@example.com", adobeUserId = "adobe-1"),
        )

        val (_, body) = frameio.bodies.single()
        val reviewers = AppJson.parseToJsonElement(body).jsonObject["data"]!!.jsonObject["reviewers"]!!.jsonObject
        assertEquals(setOf("user_ids"), reviewers.keys)
        assertEquals(listOf("u-1"), reviewers["user_ids"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun `removeShareReviewer sends adobe_user_ids when user id is null`() = runBlocking {
        frameio.on("DELETE accounts/acc/shares/sh1/reviewers", "", code = 204)

        frameio.repository.removeShareReviewer(
            "acc",
            "sh1",
            User(id = null, email = "a@example.com", adobeUserId = "2A3C@e"),
        )

        val (_, body) = frameio.bodies.single()
        val reviewers = AppJson.parseToJsonElement(body).jsonObject["data"]!!.jsonObject["reviewers"]!!.jsonObject
        assertEquals(setOf("adobe_user_ids"), reviewers.keys)
        assertEquals(listOf("2A3C@e"), reviewers["adobe_user_ids"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun `removeShareReviewer sends emails when id and adobeUserId are null`() = runBlocking {
        frameio.on("DELETE accounts/acc/shares/sh1/reviewers", "", code = 204)

        frameio.repository.removeShareReviewer("acc", "sh1", User(id = null, email = "guest@example.com"))

        val (_, body) = frameio.bodies.single()
        val reviewers = AppJson.parseToJsonElement(body).jsonObject["data"]!!.jsonObject["reviewers"]!!.jsonObject
        assertEquals(setOf("emails"), reviewers.keys)
        assertEquals(listOf("guest@example.com"), reviewers["emails"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test(expected = IllegalArgumentException::class)
    fun `removeShareReviewer rejects user with no identifier`() = runBlocking {
        frameio.repository.removeShareReviewer("acc", "sh1", User())
    }

    @Test(expected = HttpException::class)
    fun `removeShareReviewer throws HttpException on error response`() = runBlocking {
        frameio.on("DELETE accounts/acc/shares/sh1/reviewers", """{"errors":[{"detail":"Forbidden"}]}""", code = 403)
        frameio.repository.removeShareReviewer("acc", "sh1", User(id = "u-1"))
    }

    // ---- User Memberships --------------------------------------------------

    @Test fun `userMemberships decodes groups, workspaces, projects and paginates`() = runBlocking {
        var calls = 0
        frameio.duringCall = { route ->
            if (route == "GET accounts/acc/users/u1/memberships") {
                calls++
                if (calls == 1) {
                    frameio.on(
                        route,
                        """{"data":[{"type":"group","id":"g1","name":"Editors"}],"links":{"next":"/v4/accounts/acc/users/u1/memberships?after=cur2"}}""",
                    )
                } else {
                    frameio.on(
                        route,
                        page(
                            """{"type":"workspace","id":"ws1","name":"Commercial","role":"editor"}""",
                            """{"type":"project","id":"p1","name":"Saltmarsh","role":"full_access"}""",
                        ),
                    )
                }
            }
        }
        frameio.on("GET accounts/acc/users/u1/memberships", page())

        val all = frameio.repository.userMemberships("acc", "u1")

        assertEquals(2, calls)
        val membershipHeaders = frameio.headers.filter { it.first == "GET accounts/acc/users/u1/memberships" }
        assertEquals(2, membershipHeaders.size)
        assertTrue(membershipHeaders.all { it.second["api-version"] == "experimental" })
        assertEquals(listOf("g1", "ws1", "p1"), all.map { it.id })
        assertEquals(listOf("group", "workspace", "project"), all.map { it.type })
        assertEquals(listOf(null, "editor", "full_access"), all.map { it.role })
    }

    // ---- Bulk File Get -----------------------------------------------------

    @Test fun `filesBulk returns empty map for empty input without network calls`() = runBlocking {
        val result = frameio.repository.filesBulk("acc", emptyList())
        assertTrue(result.isEmpty())
        assertTrue(frameio.calls.isEmpty())
    }

    @Test fun `filesBulk deduplicates and chunks more than 50 ids`() = runBlocking {
        val ids = (1..65).map { "f$it" } + listOf("f1", "f2", "")
        var batchCalls = 0
        frameio.duringCall = { route ->
            if (route == "POST accounts/acc/files/bulk_get") {
                batchCalls++
                val sent = AppJson.parseToJsonElement(frameio.bodies.last().second)
                    .jsonObject["data"]!!.jsonObject["file_ids"]!!.jsonArray
                    .map { it.jsonPrimitive.content }
                val items = sent.joinToString(",") { id ->
                    """{"id":"$id","status":200,"file":{"id":"$id","type":"file","name":"$id.mp4"}}"""
                }
                frameio.on(route, """{"data":[$items]}""")
            }
        }
        frameio.on("POST accounts/acc/files/bulk_get", """{"data":[]}""")

        val result = frameio.repository.filesBulk("acc", ids, include = FrameioApi.INCLUDE_BROWSE)

        assertEquals(2, batchCalls)
        assertEquals(65, result.size)
        val batchSizes = frameio.bodies.map { (_, b) ->
            AppJson.parseToJsonElement(b).jsonObject["data"]!!.jsonObject["file_ids"]!!.jsonArray.size
        }
        assertEquals(listOf(50, 15), batchSizes)
    }

    @Test fun `filesBulk keeps only status 200 items from partial response`() = runBlocking {
        frameio.on(
            "POST accounts/acc/files/bulk_get",
            """{"data":[{"id":"f1","status":200,"file":{"id":"f1","type":"file","name":"ok.mp4"}},{"id":"f2","status":404,"error":{"title":"Not found","detail":"Missing"}}]}""",
        )

        val result = frameio.repository.filesBulk("acc", listOf("f1", "f2"))

        assertEquals(setOf("f1"), result.keys)
        assertFalse("f2" in result)
    }

    @Test fun `filesBulk falls back to individual file calls on 400, 403, 404, 405, 422, and 5xx`() = runBlocking {
        for (code in listOf(400, 403, 404, 405, 422, 500, 503)) {
            frameio.calls.clear()
            frameio.on("POST accounts/acc/files/bulk_get", """{"errors":[{"detail":"err"}]}""", code = code)
            frameio.on("GET accounts/acc/files/f1", data("""{"id":"f1","type":"file","name":"one.mp4"}"""))
            frameio.on("GET accounts/acc/files/f2", data("""{"id":"f2","type":"file","name":"two.mp4"}"""))

            val result = frameio.repository.filesBulk("acc", listOf("f1", "f2"))

            assertEquals("Failed fallback for HTTP $code", setOf("f1", "f2"), result.keys)
            assertTrue(frameio.calls.contains("GET accounts/acc/files/f1"))
            assertTrue(frameio.calls.contains("GET accounts/acc/files/f2"))
        }
    }

    @Test fun `filesBulk falls back to individual file calls on malformed bulk JSON`() = runBlocking {
        frameio.on("POST accounts/acc/files/bulk_get", """{"data":"not-an-array"}""")
        frameio.on("GET accounts/acc/files/f1", data("""{"id":"f1","type":"file","name":"one.mp4"}"""))
        frameio.on("GET accounts/acc/files/f2", data("""{"id":"f2","type":"file","name":"two.mp4"}"""))

        val result = frameio.repository.filesBulk("acc", listOf("f1", "f2"))

        assertEquals(setOf("f1", "f2"), result.keys)
        assertTrue(frameio.calls.contains("GET accounts/acc/files/f1"))
        assertTrue(frameio.calls.contains("GET accounts/acc/files/f2"))
    }

    @Test(expected = HttpException::class)
    fun `filesBulk propagates 401 without falling back`() {
        runBlocking {
            frameio.on("POST accounts/acc/files/bulk_get", """{"errors":[{"detail":"Unauthorized"}]}""", code = 401)
            frameio.repository.filesBulk("acc", listOf("f1", "f2"))
        }
    }

    @Test(expected = HttpException::class)
    fun `filesBulk propagates 429 without falling back`() {
        runBlocking {
            frameio.on("POST accounts/acc/files/bulk_get", """{"errors":[{"detail":"Too many requests"}]}""", code = 429)
            frameio.repository.filesBulk("acc", listOf("f1", "f2"))
        }
    }

    @Test fun `filesBulk propagates 401 and 429 on single-ID path`() = runBlocking {
        for (code in listOf(401, 429)) {
            frameio.on("GET accounts/acc/files/f1", """{"errors":[{"detail":"err"}]}""", code = code)
            val thrown = runCatching { frameio.repository.filesBulk("acc", listOf("f1")) }.exceptionOrNull()
            assertTrue("Expected HttpException for HTTP $code, got $thrown", thrown is HttpException)
            assertEquals(code, (thrown as HttpException).code())
        }
    }

    @Test fun `filesBulk propagates 401 and 429 from individual fallback calls`() = runBlocking {
        for (code in listOf(401, 429)) {
            frameio.on("POST accounts/acc/files/bulk_get", """{"errors":[{"detail":"Not found"}]}""", code = 404)
            frameio.on("GET accounts/acc/files/f1", """{"errors":[{"detail":"err"}]}""", code = code)
            frameio.on("GET accounts/acc/files/f2", data("""{"id":"f2","type":"file","name":"two.mp4"}"""))

            val thrown = runCatching { frameio.repository.filesBulk("acc", listOf("f1", "f2")) }.exceptionOrNull()
            assertTrue("Expected HttpException for HTTP $code, got $thrown", thrown is HttpException)
            assertEquals(code, (thrown as HttpException).code())
        }
    }
}
