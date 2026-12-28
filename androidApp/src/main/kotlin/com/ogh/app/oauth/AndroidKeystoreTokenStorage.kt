package com.ogh.app.oauth

import android.annotation.SuppressLint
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
 * Stores OAuth values encrypted with a non-exportable Android Keystore key.
 *
 * Encryption failures are propagated so callers never silently downgrade token storage.
 */
internal class AndroidKeystoreTokenStorage(context: Context) : TokenStorage {

    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    // Callers need the write on disk before they act on it, and run this off the main thread.
    @SuppressLint("ApplySharedPref")
    override fun writeAll(values: Map<String, String?>): Boolean {
        // Encrypt everything first so a failure leaves the stored record untouched.
        val encrypted = values.mapValues { (_, value) -> value?.let(::encrypt) }
        val editor = preferences.edit()
        for ((name, value) in encrypted) {
            if (value == null) editor.remove(name) else editor.putString(name, value)
        }
        return editor.commit()
    }

    fun write(name: String, value: String?) {
        if (value == null) {
            preferences.edit { remove(name) }
            return
        }

        preferences.edit {
            putString(name, encrypt(value))
        }
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        }
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val payload = cipher.iv + encrypted
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    override fun read(name: String): String? {
        val encoded = preferences.getString(name, null) ?: return null
        val payload = Base64.decode(encoded, Base64.NO_WRAP)
        require(payload.size > GCM_IV_LENGTH_BYTES) { "Invalid encrypted token payload" }

        val iv = payload.copyOfRange(0, GCM_IV_LENGTH_BYTES)
        val encrypted = payload.copyOfRange(GCM_IV_LENGTH_BYTES, payload.size)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(),
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv),
            )
        }
        return cipher.doFinal(encrypted).toString(Charsets.UTF_8)
    }

    override fun names(): Set<String> = preferences.all.keys.toSet()

    fun remove(vararg names: String) {
        preferences.edit {
            names.forEach(::remove)
        }
    }

    @SuppressLint("ApplySharedPref")
    override fun removeAll(names: List<String>): Boolean {
        val editor = preferences.edit()
        names.forEach(editor::remove)
        return editor.commit()
    }

    private fun getOrCreateKey(): SecretKey {
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "ogh_oauth_token_key"
        const val PREFERENCES_NAME = "ogh_oauth_tokens_v2"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_LENGTH_BYTES = 12
        const val GCM_TAG_LENGTH_BITS = 128
    }
}
