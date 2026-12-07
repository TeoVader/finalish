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
}
