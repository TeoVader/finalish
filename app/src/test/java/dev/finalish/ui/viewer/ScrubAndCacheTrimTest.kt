package dev.finalish.ui.viewer

import dev.finalish.core.data.JsonCache
import java.io.File
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScrubAndCacheTrimTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `ScrubPreviewer uses bounded warmup slots and KB cache cap`() {
        assertEquals(40, ScrubPreviewer.WARMUP_SLOTS)
        assertEquals(10 * 1024, ScrubPreviewer.MAX_CACHE_KB)
    }

    @Test fun `ScrubPreviewer trimCache keeps target and 8 most recent mp4 files`() {
        val dir = tmp.newFolder("scrub")
        val now = 1_700_000_000_000L
        val files = (1..12).map { i ->
            File(dir, "clip_$i.mp4").apply {
                writeBytes(ByteArray(16))
                setLastModified(now + i * 1_000L)
            }
        }
        val keep = files.first() // oldest, explicitly kept
        val previewer = ScrubPreviewer(OkHttpClient(), tmp.root)
        previewer.trimCache(dir, keep = keep)

        val remaining = dir.listFiles()!!.map { it.name }.toSet()
        assertTrue(keep.name in remaining)
        assertEquals(9, remaining.size) // keep + 8 newest
        for (i in 5..12) assertTrue("clip_$i.mp4" in remaining)
    }

    @Test fun `JsonCache trimDir enforces size cap on pdf, office and waveform cache folders`() {
        val now = 1_700_000_000_000L
        for (sub in listOf("pdf", "office", "waveforms")) {
            val dir = tmp.newFolder(sub)
            File(dir, "oldest.bin").apply { writeBytes(ByteArray(600)); setLastModified(now - 3_000L) }
            File(dir, "middle.bin").apply { writeBytes(ByteArray(600)); setLastModified(now - 2_000L) }
            File(dir, "newest.bin").apply { writeBytes(ByteArray(600)); setLastModified(now - 1_000L) }

            JsonCache.trimDir(dir, maxBytes = 1_200L, now = now)
            assertEquals(listOf("middle.bin", "newest.bin"), dir.list()!!.sorted())
        }
    }
}
