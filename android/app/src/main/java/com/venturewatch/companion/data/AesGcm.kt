package com.venturewatch.companion.data

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM with a random 12-byte IV per message. Output: version byte, IV, ciphertext+tag.
 * The key comes from the caller (Android Keystore in the app, a software key in unit tests).
 * [aad] binds a ciphertext to its name so one secret can't be swapped for another.
 */
object AesGcm {
    private const val FORMAT_VERSION: Byte = 1
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun encrypt(key: SecretKey, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // Let the provider pick the IV: Android Keystore keys refuse caller-supplied IVs.
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad)
        val iv = cipher.iv
        check(iv.size == IV_BYTES) { "unexpected IV size ${iv.size}" }
        return byteArrayOf(FORMAT_VERSION) + iv + cipher.doFinal(plaintext)
    }

    /** Throws [GeneralSecurityException] if the data was tampered with or the key is wrong. */
    fun decrypt(key: SecretKey, blob: ByteArray, aad: ByteArray): ByteArray {
        if (blob.size < 1 + IV_BYTES + TAG_BITS / 8 || blob[0] != FORMAT_VERSION) {
            throw GeneralSecurityException("unsupported or truncated ciphertext")
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, blob, 1, IV_BYTES))
        cipher.updateAAD(aad)
        return cipher.doFinal(blob, 1 + IV_BYTES, blob.size - 1 - IV_BYTES)
    }
}
