package com.venturewatch.companion.data

import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AesGcmTest {
    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private val key = newKey()
    private val aad = "venture-watch:ha_token".toByteArray()

    @Test
    fun roundTrip() {
        val plain = "eyJhbGciOi.secret.token".toByteArray()
        assertArrayEquals(plain, AesGcm.decrypt(key, AesGcm.encrypt(key, plain, aad), aad))
    }

    @Test
    fun sameInputEncryptsDifferentlyEachTime() {
        val plain = "same".toByteArray()
        assertFalse(AesGcm.encrypt(key, plain, aad).contentEquals(AesGcm.encrypt(key, plain, aad)))
    }

    @Test(expected = GeneralSecurityException::class)
    fun tamperedCiphertextIsRejected() {
        val blob = AesGcm.encrypt(key, "secret".toByteArray(), aad)
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 1).toByte()
        AesGcm.decrypt(key, blob, aad)
    }

    @Test(expected = GeneralSecurityException::class)
    fun wrongNameIsRejected() {
        val blob = AesGcm.encrypt(key, "secret".toByteArray(), aad)
        AesGcm.decrypt(key, blob, "venture-watch:other".toByteArray())
    }

    @Test(expected = GeneralSecurityException::class)
    fun wrongKeyIsRejected() {
        AesGcm.decrypt(newKey(), AesGcm.encrypt(key, "secret".toByteArray(), aad), aad)
    }

    @Test(expected = GeneralSecurityException::class)
    fun truncatedBlobIsRejected() {
        AesGcm.decrypt(key, byteArrayOf(1, 2, 3), aad)
    }
}
