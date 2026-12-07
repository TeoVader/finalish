package dev.finalish.core.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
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
    /** The encryption key: the Keystore's (tests: a software one, Robolectric has no Keystore). */
    keyFor: () -> SecretKey = ::keystoreKey,
) {

    private val prefs = context.getSharedPreferences("secure_store", Context.MODE_PRIVATE)

    private val key: SecretKey by lazy(keyFor)

    fun put(name: String, value: String?) = put(mapOf(name to value))

    /** Saves [values] (null removes one) in a single edit: a reader never sees part of them. */
    fun put(values: Map<String, String?>) {
        val encrypted = values.mapValues { (_, v) -> v?.let(::encrypt) }
        prefs.edit {
            encrypted.forEach { (name, v) -> if (v == null) remove(name) else putString(name, v) }
        }
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        val payload = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    fun get(name: String): String? {
        val stored = prefs.getString(name, null) ?: return null
        return runCatching {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, IV_LENGTH))
            }
            String(cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH), Charsets.UTF_8)
        }.getOrNull()
    }

    fun clear() = prefs.edit { clear() }

    private companion object {
        fun keystoreKey(): SecretKey {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            return (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey ?: KeyGenerator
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
        }

        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "finalish_tokens"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
    }
}
