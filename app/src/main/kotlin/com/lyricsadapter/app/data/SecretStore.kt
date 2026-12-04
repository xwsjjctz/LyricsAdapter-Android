package com.lyricsadapter.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val KEYSTORE = "AndroidKeyStore"
private const val KEY_ALIAS = "lyricsadapter.secrets"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val TAG_BITS = 128

/** The smallest IV the Keystore's GCM uses, and the tag every sealed value carries: part of a stored value's minimum size. */
private const val MIN_IV_BYTES = 12
private const val GCM_TAG_BYTES = TAG_BITS / 8

/** Version byte, then the IV, then at least the GCM tag over the (possibly empty) plaintext. */
private const val MIN_STORED_BYTES = 1 + MIN_IV_BYTES + GCM_TAG_BYTES

/**
 * Passwords and tokens, encrypted with an AES key that never leaves the
 * Android Keystore. A value that can no longer be decrypted (the key was
 * reset, for example after a backup was restored elsewhere) reads as absent.
 */
class SecretStore(context: Context) {
    private val prefs = context.getSharedPreferences("secrets", Context.MODE_PRIVATE)

    fun get(name: String): String? {
        val stored = prefs.getString(name, null) ?: return null
        return try {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            // A truncated or malformed value is dropped rather than indexed past its end: the store is
            // shared preferences, which anything with root (or a restored backup) can have written.
            val ivSize = bytes.firstOrNull()?.toInt()?.and(0xFF) ?: -1
            if (bytes.size < MIN_STORED_BYTES || ivSize < MIN_IV_BYTES || bytes.size < 1 + ivSize + GCM_TAG_BYTES) {
                drop(name, "malformed", null)
                return null
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 1, ivSize))
            String(cipher.doFinal(bytes, 1 + ivSize, bytes.size - 1 - ivSize), Charsets.UTF_8)
        } catch (error: AEADBadTagException) {
            // The GCM tag does not verify: the value can never decrypt again (a key reset, a restored
            // backup), so it is deleted instead of failing on every read.
            drop(name, "tag", error)
            null
        } catch (error: GeneralSecurityException) {
            // Anything else may be temporary (the Keystore being locked, for example), so the value stays.
            Log.w(TAG, "Could not decrypt $name", error)
            null
        } catch (error: IllegalArgumentException) {
            // Undecodable Base64, or an IV the cipher refuses: deterministic damage, dropped.
            drop(name, "malformed", error)
            null
        }
    }

    /** Deletes a value that can no longer be read; only its name is logged, never any part of it. */
    private fun drop(name: String, why: String, error: Throwable?) {
        if (error == null) Log.w(TAG, "Dropping $why secret $name") else Log.w(TAG, "Dropping $why secret $name", error)
        prefs.edit().remove(name).apply()
    }

    fun put(name: String, value: String?) {
        if (value == null) {
            prefs.edit().remove(name).apply()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val sealed = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val bytes = byteArrayOf(iv.size.toByte()) + iv + sealed
        prefs.edit().putString(name, Base64.encodeToString(bytes, Base64.NO_WRAP)).apply()
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val TAG = "SecretStore"
    }
}
