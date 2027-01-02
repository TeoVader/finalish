package dev.finalish.core.transfer

import android.app.DownloadManager
import androidx.core.net.toUri
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import dev.finalish.FinalishApp
import dev.finalish.core.notify.NotificationActionReceiver
import dev.finalish.testing.awaitValue
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A folder transfer the system stops (Wi-Fi lost, time limit) goes on later; only the user's Cancel
 * ends it. WorkManager cancels the worker's coroutine in both cases, as these tests do.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FinalishApp::class)
class InterruptedFolderTransferTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val c get() = FinalishApp.container(app)
    private val dm get() = app.getSystemService(DownloadManager::class.java)
    private val item = PlannedDownload("f1", "Shoot/f1.mov", 10)

    @Before fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        runBlocking { c.transfers.awaitLoaded() }
    }

    /** A folder download whose only file is already in the system's hands. */
    private fun startDownload(): Pair<File, Long> {
        val dmId = dm.enqueue(DownloadManager.Request("https://s3/f1".toUri()))
        c.transfers.upsertDeviceDownload(
            DeviceDownload(id = "e.json", accountId = "acc", name = "Shoot", folder = true, path = "Finalish/Shoot", files = 1, jobFile = "e.json"),
        )
        val file = File(folderJobDir(app), "e.json")
        writeFolderJobAtomically(
            file,
            FolderDownloadJob("acc", "Shoot", listOf(item), allowMetered = true, next = 1, entryId = "e.json", systemIds = listOf(dmId), inFlight = mapOf(dmId to item)),
        )
        return file to dmId
    }

    private fun downloadWorker() = TestListenableWorkerBuilder<FolderDownloadWorker>(app)
        .setInputData(workDataOf(FolderDownloadWorker.KEY_JOB to "e.json")).build()

    private fun entry() = c.transfers.deviceDownload("e.json")!!

    private fun inSystem(dmId: Long) = dm.query(DownloadManager.Query().setFilterById(dmId)).use { it.count == 1 }

    /** Runs the worker until its entry is Running, then [meanwhile], then stops it. */
    private fun runAndStop(meanwhile: () -> Unit = {}) = runBlocking {
        val run = async(Dispatchers.Default) { downloadWorker().doWork() }
        withTimeout(5_000) { while (entry().state != TransferState.Running) delay(10) }
        meanwhile()
        run.cancelAndJoin()
    }

    @Test fun `a folder download stopped by the system stays queued with its files`() {
        val (file, dmId) = startDownload()
        runAndStop()
        assertEquals(TransferState.Queued, entry().state)
        assertEquals(listOf(dmId), entry().systemIds)
        assertTrue(file.exists())
        assertTrue(inSystem(dmId))

        // WorkManager runs it again: it finds the file done meanwhile.
        shadowOf(shadowOf(dm).getRequest(dmId)).status = DownloadManager.STATUS_SUCCESSFUL
        runBlocking { withTimeout(5_000) { downloadWorker().doWork() } }
        assertEquals(TransferState.Done, entry().state)
        assertEquals(1, entry().saved)
        assertFalse(file.exists())
    }

    @Test fun `a folder download cancelled by the user ends`() {
        val (file, dmId) = startDownload()
        runAndStop { c.transferManager.cancelDeviceDownload("e.json") }
        assertEquals(TransferState.Cancelled, entry().state)
        assertFalse(file.exists())
        assertFalse(inSystem(dmId))
    }

    @Test fun `a cancelled run does not touch the entry its retry took over`() {
        startDownload()
        runAndStop {
            c.transferManager.cancelDeviceDownload("e.json")
            c.transfers.updateDeviceDownload("e.json") { it.copy(state = TransferState.Queued, jobFile = "retry.json", systemIds = listOf(99)) }
        }
        assertEquals(TransferState.Queued, entry().state)
        assertEquals(listOf(99L), entry().systemIds)
    }

    @Test fun `a late tap on Cancel leaves a finished download alone`() {
        startDownload()
        c.transfers.updateDeviceDownload("e.json") { it.copy(state = TransferState.Done) }
        c.transferManager.cancelDeviceDownload("e.json")
        assertEquals(TransferState.Done, entry().state)
    }

    @Test fun `the notification's Cancel goes through the receiver`() {
        for ((info, action) in listOf(
            TransferNotifications.foreground(app, 1, "Shoot", null, workId = java.util.UUID.randomUUID(), downloadId = "x") to NotificationActionReceiver.CANCEL_DOWNLOAD,
            TransferNotifications.foreground(app, 1, "Shoot", null, folderUploadJob = "x") to NotificationActionReceiver.CANCEL_FOLDER_UPLOAD,
        )) {
            val intent = shadowOf(info.notification.actions.single().actionIntent).savedIntent
            assertEquals(action, intent.action)
            assertEquals("x", intent.getStringExtra(NotificationActionReceiver.EXTRA_TRANSFER))
        }
    }

    /** An "Upload folder" into an existing folder with [files], of which [queuedFiles] were queued before a stop. */
    private fun uploadJob(files: Int, queuedFiles: Int): File {
        val local = (1..files).map { LocalFile("file:///none/$it.mov", "$it.mov", 1) }
        val job = FolderUploadJob("acc", "dest", "content://tree", listOf(PlannedFolder("Shoot", -1, local, existingId = "remote")), queuedFiles = queuedFiles)
        return File(folderUploadJobDir(app).apply { mkdirs() }, "u.json")
            .apply { writeText(folderJobJson.encodeToString(FolderUploadJob.serializer(), job)) }
    }

    private fun uploadWorker() = TestListenableWorkerBuilder<FolderUploadWorker>(app)
        .setInputData(workDataOf(FolderUploadWorker.KEY_JOB to "u.json")).build()

    @Test fun `an interrupted folder upload queues only the files left`() {
        val file = uploadJob(files = 40, queuedFiles = 32)
        runBlocking { withTimeout(10_000) { uploadWorker().doWork() } }
        assertEquals((33..40).map { "$it.mov" }, awaitValue(c.transfers.uploads) { it.size >= 8 }.map { it.name }.sorted())
        assertFalse(file.exists())
    }

    @Test fun `a folder upload keeps its job when stopped, not when cancelled`() = runBlocking {
        val file = uploadJob(files = 40, queuedFiles = 0)
        // Stopped as soon as the first files are queued.
        val run = async(Dispatchers.Default) { uploadWorker().doWork() }
        withTimeout(5_000) { while (c.transfers.uploads.value.isEmpty()) delay(1) }
        run.cancelAndJoin()
        if (file.exists()) runBlocking { withTimeout(10_000) { uploadWorker().doWork() } }
        assertEquals("each file once", 40, c.transfers.uploads.value.map { it.name }.distinct().size)
        assertEquals(40, c.transfers.uploads.value.size)

        val cancelled = uploadJob(files = 1, queuedFiles = 0)
        c.transferManager.cancelFolderUpload("u.json")
        assertFalse(cancelled.exists())
    }
}
