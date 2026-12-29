package dev.finalish.core.data

import dev.finalish.core.model.User
import dev.finalish.core.model.linkImageKey
import dev.finalish.testing.FakeFrameio.Companion.page
import dev.finalish.testing.ViewModelTest
import dev.finalish.testing.awaitValue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Guest comment authors are remembered with their avatar, a signed link: once it expires the
 * audit log is asked again, without ever losing the name or asking twice in a session. The disk
 * copy keeps only the avatar's image cache key, so an author from an earlier session is asked again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class GuestAuthorsTest : ViewModelTest() {
    private val audit = "GET accounts/acc/audit_logs"

    private val expired = "https://example.com/ann.jpg?exp=1000&sig=x"
    private val valid = "https://example.com/ann.jpg?exp=4102444800&sig=y"

    /** What an earlier session left on disk for Ann: her avatar's key, without the link. */
    private val annFromDisk = User(name = "Ann", avatarKey = linkImageKey(expired))

    @Before fun comments() {
        frameio.on(
            "GET accounts/acc/files/f1/comments",
            page("""{"id":"c1","text":"hi","created_at":"2026-01-02T10:00:00Z"}"""),
        )
    }

    /** An author remembered by an earlier session. */
    private fun remember(user: User) = runBlocking {
        JsonCache(app.cacheDir.resolve("test-api-cache"))
            .put("authors:acc", MapSerializer(String.serializer(), User.serializer()), mapOf("c1" to user))
    }

    private fun logged(avatar: String) =
        page("""{"resource_id":"c1","event_type":"comment_created","user":{"name":"Ann","avatar_url":"$avatar"}}""")

    private fun author(): User? =
        awaitValue(frameio.repository.comments("acc", "f1")) { !it.loading }.data!!.single().owner

    private fun auditCalls() = frameio.calls.count { it == audit }

    @Test fun `the audit log is never asked for a future date`() {
        val today = java.time.LocalDate.parse("2026-11-12")
        assertEquals("2026-11-12", frameio.repository.auditToDate("2026-11-11", today))
        assertEquals(null, frameio.repository.auditToDate("2026-11-12", today))
    }

    @Test fun `an expired avatar is refreshed from the audit log`() {
        remember(User(name = "Ann", avatarUrl = expired))
        frameio.on(audit, logged(valid))

        assertEquals(User(name = "Ann", avatarUrl = valid), author())
        assertEquals(1, auditCalls())

        // The fresh avatar was stored: no further lookup.
        frameio.calls.clear()
        assertEquals(User(name = "Ann", avatarUrl = valid), author())
        assertEquals(0, auditCalls())
    }

    @Test fun `a failed lookup keeps the name`() {
        remember(User(name = "Ann", avatarUrl = expired))
        frameio.on(audit, """{"errors":[]}""", code = 500)

        assertEquals(annFromDisk, author())
        assertEquals(1, auditCalls())
    }

    @Test fun `a refused lookup keeps the name and isn't repeated`() {
        remember(User(name = "Ann", avatarUrl = expired))
        frameio.on(audit, """{"errors":[]}""", code = 422)

        assertEquals("Ann", author()?.name)
        frameio.calls.clear()
        assertEquals("Ann", author()?.name)
        assertEquals(0, auditCalls())
    }

    @Test fun `an avatar from an earlier session is looked up once, its link wasn't kept`() {
        remember(User(name = "Ann", avatarUrl = valid))
        frameio.on(audit, logged(valid))

        assertEquals(User(name = "Ann", avatarUrl = valid), author())
        assertEquals(1, auditCalls())

        // Valid now, in memory: no further lookup.
        frameio.calls.clear()
        assertEquals(User(name = "Ann", avatarUrl = valid), author())
        assertEquals(0, auditCalls())
    }

    @Test fun `an author without an avatar makes no audit call`() {
        remember(User(name = "Ann"))
        frameio.on(audit, logged(valid))

        assertEquals(User(name = "Ann"), author())
        assertEquals(0, auditCalls())
    }

    @Test fun `an author the log doesn't have keeps the name and isn't looked up again`() {
        remember(User(name = "Ann", avatarUrl = expired))
        frameio.on(audit, page())

        assertEquals(annFromDisk, author())
        assertEquals(1, auditCalls())

        frameio.calls.clear()
        assertEquals(annFromDisk, author())
        assertEquals(0, auditCalls())
    }

    @Test fun `an avatar the log returns already expired isn't looked up again`() {
        remember(User(name = "Ann", avatarUrl = expired))
        frameio.on(audit, logged(expired))

        assertEquals("Ann", author()?.name)
        frameio.calls.clear()
        assertEquals("Ann", author()?.name)
        assertEquals(0, auditCalls())
    }

    @Test fun `auditDateWindows clusters dates within 6 days so from_date to to_date stays at most 7 days`() {
        val today = java.time.LocalDate.parse("2026-06-10")
        assertEquals(null, frameio.repository.parseAuditDay("not-a-date", today))
        // Clock skew past UTC midnight is clamped to today.
        assertEquals(today, frameio.repository.parseAuditDay("2026-06-11T00:01:00Z", today))
        assertEquals(null, frameio.repository.auditToDate("bad-date", today))

        val days = listOf(
            java.time.LocalDate.parse("2026-01-01"),
            java.time.LocalDate.parse("2026-01-05"),
            java.time.LocalDate.parse("2026-01-07"), // +6 days from Jan 1 -> to_date=Jan 8 (7 days span)
            java.time.LocalDate.parse("2026-01-08"), // +7 days from Jan 1 -> new window so to_date never exceeds 7 days
            java.time.LocalDate.parse("2026-06-05"),
            java.time.LocalDate.parse("2026-06-09"),
        )
        val windows = frameio.repository.auditDateWindows(days)
        assertEquals(
            listOf(
                java.time.LocalDate.parse("2026-01-01") to java.time.LocalDate.parse("2026-01-07"),
                java.time.LocalDate.parse("2026-01-08") to java.time.LocalDate.parse("2026-01-08"),
                java.time.LocalDate.parse("2026-06-05") to java.time.LocalDate.parse("2026-06-09"),
            ),
            windows,
        )
    }

    @Test fun `hitting the 30-page cap does not blacklist unfound comments`() = runBlocking {
        // Every audit page points to a fresh cursor without returning c1 -> loop stops at page 30 with after != null.
        var pageIndex = 0
        frameio.duringCall = { route ->
            if (route == audit) {
                pageIndex++
                frameio.on(
                    audit,
                    """{"data":[],"links":{"next":"/v4/accounts/acc/audit_logs?after=p$pageIndex"}}""",
                )
            }
        }
        frameio.on(audit, """{"data":[],"links":{"next":"/v4/accounts/acc/audit_logs?after=p0"}}""")

        val firstPass = frameio.repository.nameGuestAuthors(
            "acc",
            listOf(dev.finalish.core.model.Comment(id = "c1", text = "hi", createdAt = "2026-01-02T10:00:00Z")),
        )
        assertEquals(null, firstPass.single().owner)
        assertEquals(30, auditCalls())

        // Because the first pass hit the 30-page cap, c1 must NOT be blacklisted and resolves on the next lookup!
        frameio.duringCall = null
        frameio.calls.clear()
        frameio.on(audit, logged(valid))
        val secondPass = frameio.repository.nameGuestAuthors(
            "acc",
            listOf(dev.finalish.core.model.Comment(id = "c1", text = "hi", createdAt = "2026-01-02T10:00:00Z")),
        )
        assertEquals("Ann", secondPass.single().owner?.name)
        assertEquals(1, auditCalls())
    }

    @Test fun `windowed lookup resolves recent comments even when an older window fails with 422`() = runBlocking {
        var callCount = 0
        // Newest window runs first -> succeeds for c_new; older window runs second -> returns 422.
        frameio.duringCall = { route ->
            if (route == audit) {
                callCount++
                if (callCount == 1) {
                    frameio.on(
                        audit,
                        page("""{"resource_id":"c_new","event_type":"comment_created","user":{"name":"Recent Guest"}}"""),
                    )
                } else {
                    frameio.on(audit, """{"errors":[{"detail":"Out of retention"}]}""", code = 422)
                }
            }
        }
        val list = listOf(
            dev.finalish.core.model.Comment(id = "c_old", text = "old", createdAt = "2025-01-02T10:00:00Z"),
            dev.finalish.core.model.Comment(id = "c_new", text = "new", createdAt = "2026-06-02T10:00:00Z"),
        )
        val named = frameio.repository.nameGuestAuthors("acc", list, today = java.time.LocalDate.parse("2026-06-10"))
        assertEquals(null, named[0].owner)
        assertEquals("Recent Guest", named[1].owner?.name)
        assertEquals(2, auditCalls())
    }
}
