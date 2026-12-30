package dev.finalish

import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FinalishApp::class)
class AppContainerCacheTest {

    @Test fun clearCachesRemovesExportedTranscriptsAndCsvs() {
        val app = ApplicationProvider.getApplicationContext<FinalishApp>()
        val exportsDir = File(app.cacheDir, "exports").apply { mkdirs() }
        val exportedVtt = File(exportsDir, "clip_en-US.vtt").apply { writeText("WEBVTT\n") }
        val exportedCsv = File(exportsDir, "comments.csv").apply { writeText("id,text\n") }

        assertTrue(exportedVtt.exists())
        assertTrue(exportedCsv.exists())

        app.container.clearCaches()

        assertFalse(exportsDir.exists())
        assertFalse(exportedVtt.exists())
        assertFalse(exportedCsv.exists())
    }
}
