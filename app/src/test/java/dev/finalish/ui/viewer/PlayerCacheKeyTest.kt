package dev.finalish.ui.viewer

import androidx.core.net.toUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PlayerCacheKeyTest {
    @Test fun `assets host ignores signed query parameters`() {
        val a = PlayerController.cacheKey("https://assets.frame.io/uploads/f1/h264.mp4?Signature=aaa&Expires=100".toUri())
        val b = PlayerController.cacheKey("https://assets.frame.io/uploads/f1/h264.mp4?Signature=bbb&Expires=200".toUri())
        assertEquals("assets.frame.io/uploads/f1/h264.mp4", a)
        assertEquals(a, b)
    }

    @Test fun `non-assets stream URLs are hashed so signed URLs are never persisted in cache DB`() {
        val url1 = "https://stream-download.frame.io/manifest/hls.m3u8?Signature=SECRET_ONE&Key=abc"
        val url2 = "https://stream-download.frame.io/manifest/hls.m3u8?Signature=SECRET_TWO&Key=def"
        val key1 = PlayerController.cacheKey(url1.toUri())
        val key1Repeat = PlayerController.cacheKey(url1.toUri())
        val key2 = PlayerController.cacheKey(url2.toUri())

        assertTrue(key1.startsWith("stream:"))
        assertEquals(7 + 64, key1.length)
        assertEquals(key1, key1Repeat)
        assertNotEquals(key1, key2)
        assertFalse("SECRET_ONE" in key1)
        assertFalse("stream-download.frame.io" in key1)
    }
}
