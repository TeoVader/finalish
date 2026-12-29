package dev.finalish.core.auth

import android.content.Context
import android.os.Build
import android.security.keystore.BackendBusyException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import dev.finalish.core.util.AppLog
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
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

    /**
     * Immutable snapshot swapped atomically under [storeLock], so concurrent readers never observe
     * half of a [put] batch or stale secrets during [clear].
     */
    @Volatile private var cache: Map<String, Any> = emptyMap()

    @Volatile private var cachedKey: SecretKey? = null

    private fun currentKeyLocked(): SecretKey = cachedKey ?: keyFor().also { cachedKey = it }

    fun put(name: String, value: String?) = put(mapOf(name to value))

    /** Saves [values] (null removes one) in a single durable edit: a reader never sees part of them. */
    fun put(values: Map<String, String?>) = synchronized(storeLock) {
        if (values.isEmpty()) return@synchronized
        val hasNonNull = values.values.any { it != null }
        val encoded: Map<String, String?> = if (!hasNonNull) {
            values
        } else {
            val first = encryptBatchLocked(values)
            first.getOrElse { err ->
                if (isPermanentKeyError(err)) {
                    // Permanently corrupted/invalidated Keystore key: wipe encrypted prefs,
                    // regenerate the key, and retry once.
                    recoverKeystoreLocked()
                    encryptBatchLocked(values).getOrElse {
                        plainFallbackOnly(values)
                    }
                } else {
                    // Transient Keystore failure or unexpected runtime error: never destroy the
                    // key or existing tokens. Removals and non-secret lifecycle flags still apply.
                    plainFallbackOnly(values)
                }
            }
        }
        if (encoded.isEmpty()) return@synchronized
        prefs.edit(commit = true) {
            encoded.forEach { (name, v) -> if (v == null) remove(name) else putString(name, v) }
        }
        val next = HashMap(cache)
        encoded.forEach { (name, encodedVal) ->
            val plain = if (encodedVal == null) null else values[name]
            next[name] = plain ?: NULL
        }
        cache = next
    }

    /**
     * Fallback when Keystore encryption cannot succeed: never crash sign-out/clear, never write
     * secret values in plaintext, and never delete existing secrets on a failed non-null write.
     * Explicit removals (`null`) still apply, and non-secret lifecycle flags
     * ([PLAIN_FALLBACK_KEYS]) are stored with [PLAIN_PREFIX] so end-of-session cleanup still runs.
     */
    private fun plainFallbackOnly(values: Map<String, String?>): Map<String, String?> =
        buildMap {
            values.forEach { (name, v) ->
                when {
                    v == null -> put(name, null)
                    name in PLAIN_FALLBACK_KEYS -> put(name, "$PLAIN_PREFIX$v")
                }
            }
        }

    private fun encryptBatchLocked(values: Map<String, String?>): Result<Map<String, String?>> = try {
        val k = currentKeyLocked()
        Result.success(values.mapValues { (_, v) -> v?.let { encryptWith(k, it) } })
    } catch (e: GeneralSecurityException) {
        AppLog.w("SecureStore: encryption failed", e)
        Result.failure(e)
    } catch (e: ProviderException) {
        AppLog.w("SecureStore: Keystore provider failed", e)
        Result.failure(e)
    } catch (e: RuntimeException) {
        AppLog.w("SecureStore: error during encrypt", e)
        Result.failure(e)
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
                cache = cache + (name to NULL)
                return@synchronized null
            }
            if (name in PLAIN_FALLBACK_KEYS && stored.startsWith(PLAIN_PREFIX)) {
                val plain = stored.removePrefix(PLAIN_PREFIX)
                cache = cache + (name to plain)
                return@synchronized plain
            }
            try {
                val key = currentKeyLocked()
                val bytes = Base64.decode(stored, Base64.NO_WRAP)
                if (bytes.size <= IV_LENGTH) return@synchronized null
                val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                    init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, IV_LENGTH))
                }
                val decrypted = String(cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH), Charsets.UTF_8)
                cache = cache + (name to decrypted)
                decrypted
            } catch (e: Throwable) {
                if (e is Error) throw e
                AppLog.w("SecureStore: decryption failed", e)
                // Only wipe & regenerate on a permanent Keystore/key failure. Transient or
                // non-permanent errors return null without poisoning the cache so a retry succeeds.
                if (isPermanentKeyError(e)) recoverKeystoreLocked()
                null
            }
        }
    }

    fun clear() = synchronized(storeLock) {
        // Empty the cache before committing so concurrent readers wait on storeLock instead of
        // observing stale secrets while the disk clear is in progress.
        cache = emptyMap()
        prefs.edit(commit = true) { clear() }
        cache = emptyMap()
    }

    /**
     * Deletes the broken key alias, removes only encrypted entries from [prefs] (preserving
     * [PLAIN_FALLBACK_KEYS] saved with [PLAIN_PREFIX] such as `cleanup_pending`), rebuilds the
     * in-memory cache with any preserved flags, and regenerates the key.
     */
    private fun recoverKeystoreLocked() {
        cachedKey = null
        val preserved = HashMap<String, Any>()
        val toRemove = mutableListOf<String>()
        for ((k, raw) in prefs.all) {
            val str = raw as? String
            if (k in PLAIN_FALLBACK_KEYS && str != null && str.startsWith(PLAIN_PREFIX)) {
                preserved[k] = str.removePrefix(PLAIN_PREFIX)
            } else {
                toRemove += k
            }
        }
        cache = preserved
        runCatching { deleteKey() }
        if (toRemove.isNotEmpty()) {
            prefs.edit(commit = true) { toRemove.forEach(::remove) }
        }
        runCatching { keyFor().also { cachedKey = it } }
            .onFailure { AppLog.w("SecureStore: failed to regenerate Keystore key", it) }
    }

    internal companion object {
        val NULL = Any()
        const val PLAIN_PREFIX = "plain:"
        /** Non-secret session lifecycle flags that must survive even when the Keystore is broken. */
        val PLAIN_FALLBACK_KEYS = setOf("cleanup_pending", "session_expired")

        /**
         * True only when [t] (or its cause chain) represents a permanent Keystore / key failure
         * requiring alias deletion and regeneration. Explicitly excludes transient failures such as
         * [BackendBusyException] (API 31+), transient [android.security.KeyStoreException] (API 33+),
         * and generic non-[ProviderException] runtime errors.
         */
        internal fun isPermanentKeyError(t: Throwable): Boolean {
            val chain = generateSequence<Throwable>(t) { it.cause }.take(8).toList()
            if (chain.any { isTransientKeystoreError(it) }) return false
            return chain.any {
                it is InvalidKeyException ||
                    it is UnrecoverableKeyException ||
                    it is KeyStoreException ||
                    it is ProviderException
            }
        }

        private fun isTransientKeystoreError(t: Throwable): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t is BackendBusyException) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                t is android.security.KeyStoreException &&
                t.isTransientFailure
            ) return true
            return false
        }

        fun keystoreKey(): SecretKey {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = try {
                (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
            } catch (e: GeneralSecurityException) {
                if (!isPermanentKeyError(e)) throw e
                AppLog.w("SecureStore: corrupted Keystore entry, regenerating", e)
                runCatching { ks.deleteEntry(ALIAS) }
                null
            } catch (e: ProviderException) {
                if (!isPermanentKeyError(e)) throw e
                AppLog.w("SecureStore: permanent Keystore provider error reading alias, regenerating", e)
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
