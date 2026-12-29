package dev.finalish.core.auth

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import dev.finalish.core.network.AppJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A sign-out never leaves the previous session's transfers behind (issue #71): the cleanup is
 * noted in the same edit that removes the tokens, and a cleanup that failed runs again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SignOutCleanupTest {
    private val app get() = RuntimeEnvironment.getApplication()
    // Robolectric has no Android Keystore: a software key.
    private val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After fun tearDown() = scope.cancel()

    private fun store() = SecureStore(app) { key }

    private fun auth() = AuthManager(app, OkHttpClient(), AppJson, scope, store())

    private fun signedIn(): AuthManager {
        store().put(mapOf("access" to "token", "refresh" to "refresh-token"))
        return auth().also { assertTrue(it.state.value is AuthState.SignedIn) }
    }

    @Test fun `the cleanup is noted no later than the tokens are removed`() {
        val auth = signedIn()
        val prefs = app.getSharedPreferences("secure_store", Context.MODE_PRIVATE)
        // Each time the access token is removed: was the cleanup already noted?
        val noted = mutableListOf<Boolean>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, k -> if (k == "access") noted += p.contains("cleanup_pending") }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        auth.signOut(expired = true)
        shadowOf(Looper.getMainLooper()).idle()
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        assertEquals(listOf(true), noted)
        assertNull(store().get("access"))
        assertEquals("1", store().get("cleanup_pending"))
    }

    @Test fun `a cleanup that failed runs again on the next start`() = runBlocking {
        val auth = signedIn()
        auth.attachSessionCleanup { throw java.io.IOException("Transfers not cleared") }
        auth.signOut(expired = true)
        auth.awaitSessionCleanup()
        assertEquals("1", store().get("cleanup_pending"))
        // The next start: the cleanup runs again, and once it succeeds the flag is cleared.
        val next = auth()
        var ran = false
        next.attachSessionCleanup { ran = true }
        next.awaitSessionCleanup()
        assertTrue(ran)
        assertNull(store().get("cleanup_pending"))
    }

    @Test fun `isLoopback requires http, exact loopback host and unprivileged port`() {
        assertTrue(ImsConfig("cid", "http://127.0.0.1:8765/callback").isLoopback)
        assertTrue(ImsConfig("cid", "http://localhost:8765/callback").isLoopback)
        assertTrue(ImsConfig("cid", "HTTP://LOCALHOST:65535/callback").isLoopback)

        org.junit.Assert.assertFalse(ImsConfig("cid", "http://127.0.0.1.evil.com:8765/callback").isLoopback)
        org.junit.Assert.assertFalse(ImsConfig("cid", "http://localhost.evil.com:8765/callback").isLoopback)
        org.junit.Assert.assertFalse(ImsConfig("cid", "http://127.0.0.1:80/callback").isLoopback)
        org.junit.Assert.assertFalse(ImsConfig("cid", "http://127.0.0.1/callback").isLoopback)
        org.junit.Assert.assertFalse(ImsConfig("cid", "https://127.0.0.1:8765/callback").isLoopback)
        org.junit.Assert.assertFalse(ImsConfig("cid", "http://user@127.0.0.1:8765/callback").isLoopback)
    }

    @Test fun `sign-out helpers clear plan limits, remembered frame plan, activity session and expired upload partUrls`(): Unit = runBlocking {
        // PlanLimits & FramePlan
        dev.finalish.core.network.PlanLimits.seed("acc-free", 2_000_000_000L)
        assertTrue(dev.finalish.core.network.PlanLimits.isFreeAccount("acc-free"))
        assertTrue(dev.finalish.core.network.PlanLimits.lacks("acc-free", "watermark"))
        dev.finalish.core.feedback.FramePlan.remember(app, dev.finalish.core.feedback.FramePlan.Pro)
        assertEquals(dev.finalish.core.feedback.FramePlan.Pro, dev.finalish.core.feedback.FramePlan.remembered(app, "acc-free"))

        dev.finalish.core.network.PlanLimits.clear()
        dev.finalish.core.feedback.FramePlan.clear(app)
        org.junit.Assert.assertFalse(dev.finalish.core.network.PlanLimits.isFreeAccount("acc-free"))
        org.junit.Assert.assertFalse(dev.finalish.core.network.PlanLimits.lacks("acc-free", "watermark"))
        assertEquals(dev.finalish.core.feedback.FramePlan.Unknown, dev.finalish.core.feedback.FramePlan.remembered(app, "acc-free"))

        // ActivityWatch session epoch fence
        val watch = dev.finalish.core.notify.ActivityWatch(app)
        val epoch = watch.session()
        watch.watchFile("acc", "proj", "f1", "clip.mp4", null)
        watch.clearAll()
        org.junit.Assert.assertFalse(watch.isSession(epoch))
        watch.updateIfSession(epoch) { s ->
            s.copy(files = listOf(dev.finalish.core.notify.WatchedFile("stale", "acc", "proj", "stale.mp4")))
        }
        assertTrue(watch.snapshot().files.isEmpty())

        // TransferManager.pruneExpiredPartUrls clears expired presigned URLs only
        val root = java.io.File(app.cacheDir, "prune-test-${System.nanoTime()}").apply { mkdirs() }
        val transferStore = dev.finalish.core.transfer.TransferStore(root)
        val now = 100_000_000L
        val parts = listOf(dev.finalish.core.model.UploadUrl(url = "https://s3.invalid/p1?sig=1", size = 100L))
        transferStore.addUpload(
            dev.finalish.core.transfer.UploadItem(
                id = "expired", accountId = "a", folderId = "f", uri = "content://x/1", name = "a.mp4",
                mimeType = "video/mp4", totalBytes = 100, partUrls = parts,
                partsCreatedAt = now - dev.finalish.core.transfer.UploadWorker.RESUME_WINDOW_MS - 1,
            ),
        )
        transferStore.addUpload(
            dev.finalish.core.transfer.UploadItem(
                id = "fresh", accountId = "a", folderId = "f", uri = "content://x/2", name = "b.mp4",
                mimeType = "video/mp4", totalBytes = 100, partUrls = parts,
                partsCreatedAt = now - 60_000L,
            ),
        )
        val settings = dev.finalish.core.data.SettingsStore(app, scope)
        val tm = dev.finalish.core.transfer.TransferManager(app, transferStore, settings, scope)
        tm.pruneExpiredPartUrls(now)
        assertNull(transferStore.upload("expired")?.partUrls)
        assertEquals(parts, transferStore.upload("fresh")?.partUrls)
        root.deleteRecursively()
    }
}
