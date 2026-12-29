package dev.finalish.core.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import dev.finalish.core.util.AppLog
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Small key/value store whose values are encrypted with an AES-GCM key that never
 * leaves the Android Keystore. Used for the OAuth tokens.
 */
class SecureStore(
    context: Context,
    /** Deletes a broken key alias before regenerating it (tests override to verify recovery). */
    private val deleteKey: () -> Unit = ::deleteKeystoreKey,
    /** The encryption key: the Keystore's (tests: a software one, Robolectric has no Keystore). */
    private val keyFor: () -> SecretKey = ::keystoreKey,
) {

    private val prefs = context.getSharedPreferences("secure_store", Context.MODE_PRIVATE)
    private val storeLock = Any()
    private val cache = ConcurrentHashMap<String, Any>()

    @Volatile private var cachedKey: SecretKey? = null

    private fun currentKey(): SecretKey = cachedKey ?: synchronized(storeLock) {
        cachedKey ?: keyFor().also { cachedKey = it }
    }

    fun put(name: String, value: String?) = put(mapOf(name to value))

    /** Saves [values] (null removes one) in a single durable edit: a reader never sees part of them. */
    fun put(values: Map<String, String?>) = synchronized(storeLock) {
        if (values.isEmpty()) return@synchronized
        val hasNonNull = values.values.any { it != null }
        val encoded: Map<String, String?> = if (!hasNonNull) {
            values
        } else {
            encryptBatch(values) ?: run {
                // Corrupted/invalidated Keystore key: wipe unreadable prefs, regenerate key, retry once.
                recoverKeystoreLocked()
                encryptBatch(values) ?: run {
                    // Keystore completely unusable: never crash sign-out/clear. Removals still apply,
                    // and non-secret flags (cleanup_pending, session_expired) fall back to a tagged
                    // plain entry so end-of-session cleanup still runs on the next launch.
                    values.mapValues { (name, v) ->
                        if (v != null && name in PLAIN_FALLBACK_KEYS) "$PLAIN_PREFIX$v" else null
                    }
                }
            }
        }
        prefs.edit(commit = true) {
            encoded.forEach { (name, v) -> if (v == null) remove(name) else putString(name, v) }
        }
        encoded.forEach { (name, encodedVal) ->
            val plain = if (encodedVal == null) null else values[name]
            cache[name] = plain ?: NULL
        }
    }

    private fun encryptBatch(values: Map<String, String?>): Map<String, String?>? = try {
        val k = currentKey()
        values.mapValues { (_, v) -> v?.let { encryptWith(k, it) } }
    } catch (e: GeneralSecurityException) {
        AppLog.w("SecureStore: encryption failed", e)
        null
    } catch (e: ProviderException) {
        AppLog.w("SecureStore: Keystore provider failed", e)
        null
    } catch (e: RuntimeException) {
        AppLog.w("SecureStore: Keystore error during encrypt", e)
        null
    }

    private fun encryptWith(key: SecretKey, value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        val payload = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    fun get(name: String): String? {
        cache[name]?.let { return if (it === NULL) null else it as String }
        return synchronized(storeLock) {
            cache[name]?.let { return@synchronized if (it === NULL) null else it as String }
            val stored = prefs.getString(name, null) ?: run {
                cache[name] = NULL
                return@synchronized null
            }
            if (name in PLAIN_FALLBACK_KEYS && stored.startsWith(PLAIN_PREFIX)) {
                val plain = stored.removePrefix(PLAIN_PREFIX)
                cache[name] = plain
                return@synchronized plain
            }
            val decrypted = try {
                val key = currentKey()
                val bytes = Base64.decode(stored, Base64.NO_WRAP)
                if (bytes.size <= IV_LENGTH) null
                else {
                    val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, IV_LENGTH))
                    }
                    String(cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH), Charsets.UTF_8)
                }
            } catch (e: ProviderException) {
                AppLog.w("SecureStore: Keystore provider failed on read", e)
                recoverKeystoreLocked()
                null
            } catch (e: GeneralSecurityException) {
                AppLog.w("SecureStore: decryption failed", e)
                if (isKeyError(e)) recoverKeystoreLocked()
                null
            } catch (e: RuntimeException) {
                AppLog.w("SecureStore: Keystore error on read", e)
                if (e !is IllegalArgumentException) recoverKeystoreLocked()
                null
            }
            cache[name] = decrypted ?: NULL
            decrypted
        }
    }

    fun clear() = synchronized(storeLock) {
        prefs.edit(commit = true) { clear() }
        cache.clear()
    }

    private fun recoverKeystoreLocked() {
        cachedKey = null
        cache.clear()
        runCatching { deleteKey() }
        prefs.edit(commit = true) { clear() }
        runCatching { keyFor().also { cachedKey = it } }
            .onFailure { AppLog.w("SecureStore: failed to regenerate Keystore key", it) }
    }

    private fun isKeyError(e: GeneralSecurityException): Boolean =
        e is java.security.InvalidKeyException ||
            e is java.security.UnrecoverableKeyException ||
            e is java.security.KeyStoreException

    private companion object {
        val NULL = Any()
        const val PLAIN_PREFIX = "plain:"
        /** Non-secret session lifecycle flags that must survive even when the Keystore is broken. */
        val PLAIN_FALLBACK_KEYS = setOf("cleanup_pending", "session_expired")

        fun keystoreKey(): SecretKey {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = try {
                (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
            } catch (e: GeneralSecurityException) {
                AppLog.w("SecureStore: corrupted Keystore entry, regenerating", e)
                runCatching { ks.deleteEntry(ALIAS) }
                null
            } catch (e: ProviderException) {
                AppLog.w("SecureStore: Keystore provider error reading alias, regenerating", e)
                runCatching { ks.deleteEntry(ALIAS) }
                null
            } catch (e: RuntimeException) {
                AppLog.w("SecureStore: runtime error reading Keystore alias, regenerating", e)
                runCatching { ks.deleteEntry(ALIAS) }
                null
            }
            if (existing != null) return existing
            return generateKeystoreKey()
        }

        fun generateKeystoreKey(): SecretKey = KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            .apply {
                init(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
            }
            .generateKey()

        fun deleteKeystoreKey() {
            runCatching {
                val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
            }
        }

        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "finalish_tokens"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
    }
}
