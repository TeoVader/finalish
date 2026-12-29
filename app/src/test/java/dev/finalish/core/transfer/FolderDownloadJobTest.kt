package dev.finalish.core.transfer

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FolderDownloadJobTest {
    @get:Rule val dir = TemporaryFolder()

    @Test fun `job JSON without systemIds decodes with empty list for backwards compatibility`() {
        val legacyJson = """{"account":"a1","folderName":"Dailies","items":[{"fileId":"f1","path":"Dailies/clip.mp4","size":1024}],"allowMetered":true,"next":1,"skipped":0,"failed":0,"entryId":"e1"}"""
        val decoded = folderJobJson.decodeFromString(FolderDownloadJob.serializer(), legacyJson)
        assertEquals(emptyList<Long>(), decoded.systemIds)
        assertEquals(1, decoded.next)
        assertEquals("e1", decoded.entryId)
    }

    @Test fun `writeFolderJobAtomically persists systemIds and leaves no temp file`() {
        val target = File(dir.root, "job.json")
        val job = FolderDownloadJob(
            account = "a1",
            folderName = "Dailies",
            items = listOf(PlannedDownload("f1", "Dailies/clip.mp4", 2048)),
            allowMetered = false,
            next = 1,
            entryId = "entry-1",
            systemIds = listOf(42L, 43L),
        )
        writeFolderJobAtomically(target, job)

        assertTrue(target.exists())
        assertFalse(File(dir.root, "job.json.tmp").exists())
        val roundTripped = folderJobJson.decodeFromString(FolderDownloadJob.serializer(), target.readText())
        assertEquals(listOf(42L, 43L), roundTripped.systemIds)
        assertEquals(job, roundTripped)
    }
}
