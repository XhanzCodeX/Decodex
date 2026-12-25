package com.farhan.ohqtyscanner

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Rahasia (API key AI) disimpan terenkripsi AES-GCM; kuncinya ada di Android Keystore. */
object SecureStore {
    private const val ALIAS = "ohqty_secret"
    private const val PREFIX = "enc1:"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    fun put(prefs: SharedPreferences, name: String, value: String) {
        val stored = if (value.isEmpty()) "" else try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            val data = c.iv + c.doFinal(value.toByteArray(Charsets.UTF_8))
            PREFIX + Base64.encodeToString(data, Base64.NO_WRAP)
        } catch (_: Exception) {
            value // Keystore HP bermasalah: tetap tersimpan supaya fitur AI tidak mati.
        }
        prefs.edit().putString(name, stored).apply()
    }

    fun get(prefs: SharedPreferences, name: String): String {
        val raw = prefs.getString(name, "").orEmpty()
        if (raw.isEmpty()) return ""
        if (!raw.startsWith(PREFIX)) {
            put(prefs, name, raw) // key lama yang masih polos langsung dienkripsi
            return raw
        }
        return try {
            val data = Base64.decode(raw.removePrefix(PREFIX), Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
            String(c.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
        } catch (_: Exception) { "" }
    }
}
