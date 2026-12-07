package dev.finalish.ui.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class StillFileNameTest {
    @Test fun `keeps an ordinary name`() {
        assertEquals("clip_00-00-01-12.png", stillFileName("clip.mov", "00-00-01-12"))
    }

    @Test fun `a server name can't leave the target folder`() {
        listOf("../../evil.mov", "a/b/c.mov", "..\\x.mov", "..", "/").forEach { name ->
            val out = stillFileName(name, "00-00-00-00")
            assertFalse(out, '/' in out || '\\' in out || out.startsWith("."))
        }
        assertEquals("frame_00-00-00-00.png", stillFileName("..", "00-00-00-00"))
    }
}
