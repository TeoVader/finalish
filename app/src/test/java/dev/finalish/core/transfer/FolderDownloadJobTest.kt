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

    @Test fun `job JSON without systemIds or inFlight decodes with empty defaults for backwards compatibility`() {
        val legacyJson = """{"account":"a1","folderName":"Dailies","items":[{"fileId":"f1","path":"Dailies/clip.mp4","size":1024}],"allowMetered":true,"next":1,"skipped":0,"failed":0,"entryId":"e1"}"""
        val decoded = folderJobJson.decodeFromString(FolderDownloadJob.serializer(), legacyJson)
        assertEquals(emptyList<Long>(), decoded.systemIds)
        assertEquals(emptyMap<Long, PlannedDownload>(), decoded.inFlight)
        assertEquals(1, decoded.next)
        assertEquals("e1", decoded.entryId)
    }

    @Test fun `writeFolderJobAtomically persists systemIds, inFlight items and failed count without temp file`() {
        val target = File(dir.root, "job.json")
        val item1 = PlannedDownload("f1", "Dailies/clip1.mp4", 2048)
        val item2 = PlannedDownload("f2", "Dailies/clip2.mp4", 4096)
        val job = FolderDownloadJob(
            account = "a1",
            folderName = "Dailies",
            items = listOf(item1, item2),
            allowMetered = false,
            next = 2,
            failed = 1,
            entryId = "entry-1",
            systemIds = listOf(42L, 43L),
            inFlight = mapOf(42L to item1, 43L to item2),
        )
        writeFolderJobAtomically(target, job)

        assertTrue(target.exists())
        assertFalse(File(dir.root, "job.json.tmp").exists())
        val roundTripped = folderJobJson.decodeFromString(FolderDownloadJob.serializer(), target.readText())
        assertEquals(listOf(42L, 43L), roundTripped.systemIds)
        assertEquals(mapOf(42L to item1, 43L to item2), roundTripped.inFlight)
        assertEquals(1, roundTripped.failed)
        assertEquals(job, roundTripped)
    }
}
