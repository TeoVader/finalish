package dev.finalish.core.transfer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How CommentSyncWorker recognises an offline comment that already reached Frame.io. */
class CommentDedupTest {
    @Test fun `identical text matches`() {
        assertTrue(sameCommentText("Fix the logo at 00:12", "Fix the logo at 00:12"))
    }

    @Test fun `whitespace Frame io tidied still matches`() {
        assertTrue(sameCommentText("Fix the logo", "  Fix the logo\n"))
        assertTrue(sameCommentText("Line one\r\nLine two", "Line one\nLine two"))
        assertTrue(sameCommentText("Too  dark here", "Too dark here"))
        assertTrue(sameCommentText("Too dark", "Too dark"))
        assertTrue(sameCommentText("Too dark​", "Too dark"))
    }

    @Test fun `composed and decomposed accents match`() {
        assertTrue(sameCommentText("Perché", "Perché"))
    }

    @Test fun `a different comment never matches`() {
        assertFalse(sameCommentText("Fix the logo", "Fix the logos"))
        assertFalse(sameCommentText("fix the logo", "Fix the logo"))
        assertFalse(sameCommentText("Fix the logo.", "Fix the logo"))
        assertFalse(sameCommentText("@Anna fix the logo", "Fix the logo"))
        assertFalse(sameCommentText("Fixthe logo", "Fix the logo"))
        assertFalse(sameCommentText(null, "Fix the logo"))
        assertFalse(sameCommentText("", "Fix the logo"))
    }

    @Test fun `joiners that change what is shown still count`() {
        // Woman technologist (ZWJ sequence) is not a woman followed by a laptop.
        assertFalse(sameCommentText("\uD83D\uDC69\u200D\uD83D\uDCBB", "\uD83D\uDC69\uD83D\uDCBB"))
        // ZWNJ changes how Persian text is written.
        assertFalse(sameCommentText("\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645", "\u0645\u06CC\u062E\u0648\u0627\u0647\u0645"))
    }

    @Test fun `different author does not deduplicate our offline comment`() {
        val draft = dev.finalish.core.data.CommentDraft(text = "OK", frame = 120)
        val createdAt = "2026-12-29T10:00:00Z"
        val earliest = java.time.Instant.parse("2026-12-29T09:55:00Z").toEpochMilli()
        val colleague = dev.finalish.core.model.Comment(
            id = "c1", text = "OK",
            timestamp = kotlinx.serialization.json.JsonPrimitive(120),
            owner = dev.finalish.core.model.User(id = "user-colleague"),
            createdAt = createdAt,
        )
        val mine = colleague.copy(owner = dev.finalish.core.model.User(id = "user-me"))

        assertFalse(isSamePostedComment(colleague, draft, myUserId = "user-me", earliestMs = earliest))
        assertTrue(isSamePostedComment(mine, draft, myUserId = "user-me", earliestMs = earliest))
    }

    @Test fun `frame tolerance is plus or minus 1 frame and untimed does not match timed`() {
        val createdAt = "2026-12-29T10:00:00Z"
        val earliest = java.time.Instant.parse("2026-12-29T09:55:00Z").toEpochMilli()
        val me = dev.finalish.core.model.User(id = "user-me")
        fun posted(frame: Int?, page: Int? = null) = dev.finalish.core.model.Comment(
            id = "c1", text = "OK",
            timestamp = frame?.let { kotlinx.serialization.json.JsonPrimitive(it) },
            page = page, owner = me, createdAt = createdAt,
        )

        val timedDraft = dev.finalish.core.data.CommentDraft(text = "OK", frame = 120)
        assertTrue(isSamePostedComment(posted(119), timedDraft, "user-me", earliest))
        assertTrue(isSamePostedComment(posted(120), timedDraft, "user-me", earliest))
        assertTrue(isSamePostedComment(posted(121), timedDraft, "user-me", earliest))
        assertFalse(isSamePostedComment(posted(122), timedDraft, "user-me", earliest))
        assertFalse(isSamePostedComment(posted(null), timedDraft, "user-me", earliest))

        val untimedDraft = dev.finalish.core.data.CommentDraft(text = "OK", frame = null)
        assertTrue(isSamePostedComment(posted(null), untimedDraft, "user-me", earliest))
        assertFalse(isSamePostedComment(posted(120), untimedDraft, "user-me", earliest))

        val pdfDraft = dev.finalish.core.data.CommentDraft(text = "OK", page = 3)
        assertTrue(isSamePostedComment(posted(null, page = 3), pdfDraft, "user-me", earliest))
        assertFalse(isSamePostedComment(posted(null, page = 4), pdfDraft, "user-me", earliest))
    }
}
