package com.projcast.phone.data

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object SecretStore {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "projcast_phone_prefs_master_key"
    private const val PREFIX_V1 = "enc:v1:"
    private const val PREFIX_V2 = "enc:v2:"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    @Volatile
    private var cachedMasterKey: SecretKey? = null

    @Synchronized
    private fun getOrCreateMasterKey(): SecretKey {
        cachedMasterKey?.let { return it }
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) {
            cachedMasterKey = existing
            return existing
        }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey().also { cachedMasterKey = it }
    }

    fun getSecret(prefs: SharedPreferences, key: String): String? {
        val raw = prefs.getString(key, null)?.takeIf { it.isNotBlank() } ?: return null
        if (raw.startsWith(PREFIX_V2)) {
            return runCatching {
                val combined = Base64.decode(raw.removePrefix(PREFIX_V2), Base64.NO_WRAP)
                if (combined.size <= IV_LEN) return@runCatching null
                val iv = combined.copyOfRange(0, IV_LEN)
                val ciphertext = combined.copyOfRange(IV_LEN, combined.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(TAG_BITS, iv))
                cipher.updateAAD(key.toByteArray(Charsets.UTF_8))
                String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            }.getOrNull()
        }
        if (raw.startsWith(PREFIX_V1)) {
            val migrated = runCatching {
                val combined = Base64.decode(raw.removePrefix(PREFIX_V1), Base64.NO_WRAP)
                if (combined.size <= IV_LEN) return@runCatching null
                val iv = combined.copyOfRange(0, IV_LEN)
                val ciphertext = combined.copyOfRange(IV_LEN, combined.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(TAG_BITS, iv))
                String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            }.getOrNull()
            if (migrated != null) {
                putSecret(prefs, key, migrated)
            }
            return migrated
        }
        // Reject unencrypted plaintext entries
        prefs.edit().remove(key).apply()
        return null
    }

    @Synchronized
    private fun resetMasterKey(): SecretKey {
        cachedMasterKey = null
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS)
            }
        }
        return getOrCreateMasterKey()
    }

    fun putSecret(prefs: SharedPreferences, key: String, value: String?) {
        if (value.isNullOrBlank()) {
            prefs.edit().remove(key).apply()
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        try {
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
        } catch (_: GeneralSecurityException) {
            cipher.init(Cipher.ENCRYPT_MODE, resetMasterKey())
        }
        cipher.updateAAD(key.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        val encoded = PREFIX_V2 + Base64.encodeToString(combined, Base64.NO_WRAP)
        prefs.edit().putString(key, encoded).apply()
    }
}
