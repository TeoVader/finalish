package dev.finalish.core.auth

import android.content.Context
import java.security.ProviderException
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SecureStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test fun `in-memory cache serves repeated reads and misses without re-querying key`() {
        val keyCalls = AtomicInteger()
        val key = newKey()
        val store = SecureStore(app, keyFor = { keyCalls.incrementAndGet(); key })

        // First miss caches NULL sentinel without touching Keystore.
        assertNull(store.get("missing"))
        assertNull(store.get("missing"))
        assertEquals(0, keyCalls.get())

        store.put("access", "tok-1")
        assertEquals(1, keyCalls.get())
        assertEquals("tok-1", store.get("access"))
        assertEquals("tok-1", store.get("access"))

        // Even if underlying prefs were mutated externally, the in-memory cache serves the cached value.
        app.getSharedPreferences("secure_store", Context.MODE_PRIVATE).edit().remove("access").commit()
        assertEquals("tok-1", store.get("access"))

        // put(null) updates cache to NULL sentinel; clear() flushes cache.
        store.put("access", null)
        assertNull(store.get("access"))
        store.put("refresh", "ref-1")
        assertEquals("ref-1", store.get("refresh"))
        store.clear()
        assertNull(store.get("refresh"))
    }

    @Test fun `put and clear commit durably and are visible to a fresh store instance`() {
        val key = newKey()
        val writer = SecureStore(app, keyFor = { key })
        writer.put(mapOf("access" to "abc", "refresh" to "xyz"))

        val reader = SecureStore(app, keyFor = { key })
        assertEquals("abc", reader.get("access"))
        assertEquals("xyz", reader.get("refresh"))

        writer.clear()
        val afterClear = SecureStore(app, keyFor = { key })
        assertNull(afterClear.get("access"))
        assertNull(afterClear.get("refresh"))
    }

    @Test fun `corrupted keystore key triggers alias deletion, prefs wipe and key regeneration`() {
        val goodKey = newKey()
        val attempts = AtomicInteger()
        val deleted = AtomicInteger()
        // Pre-populate stale unreadable prefs.
        app.getSharedPreferences("secure_store", Context.MODE_PRIVATE)
            .edit().putString("stale", "not-valid-ciphertext").commit()

        val store = SecureStore(
            app,
            keyFor = {
                if (attempts.incrementAndGet() == 1) throw ProviderException("Keystore key permanently invalidated")
                goodKey
            },
            deleteKey = { deleted.incrementAndGet() },
        )

        store.put("access", "fresh-token")

        assertEquals(1, deleted.get())
        assertEquals(2, attempts.get())
        assertEquals("fresh-token", store.get("access"))
        assertFalse(app.getSharedPreferences("secure_store", Context.MODE_PRIVATE).contains("stale"))
    }

    @Test fun `permanently broken keystore never crashes sign-out and preserves cleanup flag without storing secrets in plaintext`() {
        val prefs = app.getSharedPreferences("secure_store", Context.MODE_PRIVATE)
        prefs.edit().putString("access", "old-cipher").putString("refresh", "old-refresh").commit()

        val broken = SecureStore(
            app,
            keyFor = { throw ProviderException("Hardware Keystore unavailable") },
            deleteKey = {},
        )

        // Simulates AuthManager.signOut(): removes tokens and records cleanup_pending = "1".
        broken.put(mapOf("cleanup_pending" to "1", "access" to null, "refresh" to null))
        assertNull(broken.get("access"))
        assertNull(broken.get("refresh"))
        assertFalse(prefs.contains("access"))
        assertFalse(prefs.contains("refresh"))
        assertEquals("1", broken.get("cleanup_pending"))

        // Fresh instance on next process start still reads cleanup_pending = "1".
        val nextStart = SecureStore(
            app,
            keyFor = { throw ProviderException("Hardware Keystore unavailable") },
            deleteKey = {},
        )
        assertEquals("1", nextStart.get("cleanup_pending"))

        // Secrets must NEVER be written in plaintext when Keystore is dead.
        broken.put("access", "top-secret-token")
        assertNull(broken.get("access"))
        assertFalse(prefs.contains("access"))

        // clear() must never crash either.
        broken.clear()
        assertNotNull(prefs)
        assertTrue(prefs.all.isEmpty())
    }
}
