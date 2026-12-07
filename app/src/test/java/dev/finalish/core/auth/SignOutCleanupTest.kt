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
}
