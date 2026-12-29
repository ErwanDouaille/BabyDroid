package com.babydroid

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Remembers the monitor password so it is typed once per phone.
 *
 * The password is encrypted with a key held in the Android Keystore (hardware-backed where
 * the phone supports it); that key cannot be exported, so the saved value is useless when
 * copied off the phone (backup, file extraction, rooted file access).
 */
object PasswordStore {
    const val BABY = "babyPasswordEnc"
    const val PARENT = "parentPasswordEnc"

    private const val PREFS = "babydroid"
    private const val KEY_ALIAS = "babydroid-password"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val IV_BYTES = 12

    fun load(context: Context, name: String): String = try {
        val stored = prefs(context).getString(name, null)
        if (stored == null) "" else {
            val data = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, IV_BYTES))
            String(cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES))
        }
    } catch (e: Exception) {
        "" // key lost or data unreadable: the password just has to be typed again
    }

    fun save(context: Context, name: String, password: String) {
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val data = cipher.iv + cipher.doFinal(password.toByteArray())
            prefs(context).edit().putString(name, Base64.encodeToString(data, Base64.NO_WRAP)).apply()
        } catch (e: Exception) {
            prefs(context).edit().remove(name).apply() // never fall back to storing it in clear
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }
}
