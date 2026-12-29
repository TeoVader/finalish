package dev.finalish.core.data

import androidx.core.net.toUri
import dev.finalish.core.data.FrameLinks.Parsed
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
        assertTrue(FrameLinks.handles("https://f.io/abc123".toUri()))
        assertFalse(FrameLinks.handles("http://next.frame.io/project/p1/view/f1".toUri()))
        assertFalse(FrameLinks.handles("http://f.io/abc123".toUri()))
        assertFalse(FrameLinks.handles("https://evil.example/project/p1".toUri()))
    }

    @Test
    fun `file view link`() {
        assertEquals(Parsed.View("f1"), parse("/project/p1/view/f1"))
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
