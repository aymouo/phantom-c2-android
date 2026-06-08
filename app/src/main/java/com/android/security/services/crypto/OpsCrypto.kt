package com.android.security.services.crypto

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object OpsCrypto {
    private const val ALGO = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val PBKDF2_ITER = 120000

    @Volatile private var passphrase: String = "PhantomC2!DefaultChangeMe_2026"
    @Volatile private var salt: ByteArray = "PhantomC2Salt_v1".toByteArray()
    @Volatile private var key: SecretKeySpec? = null

    fun init(pass: String, inputSalt: String = "PhantomC2Salt_v1") {
        passphrase = pass
        salt = inputSalt.toByteArray()
        key = null // force re-derive
    }

    private fun getKey(): SecretKeySpec {
        if (key == null) {
            val spec = PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ITER, KEY_BITS)
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            key = SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        }
        return key!!
    }

    fun encrypt(plaintext: String): String {
        val k = getKey()
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(ALGO).apply {
            init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(TAG_BITS, iv))
        }
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(iv + ct)
    }

    fun decrypt(encoded: String): String? {
        val raw = Base64.getDecoder().decode(encoded)
        val iv = if (raw.size >= IV_BYTES) raw.sliceArray(0 until IV_BYTES) else return null
        val ct = raw.sliceArray(IV_BYTES until raw.size)
        val cipher = Cipher.getInstance(ALGO).apply {
            init(Cipher.DECRYPT_MODE, getKey(), GCMParameterSpec(TAG_BITS, iv))
        }
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    fun encryptBytes(data: ByteArray): ByteArray {
        val k = getKey()
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(ALGO).apply {
            init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(TAG_BITS, iv))
        }
        return iv + cipher.doFinal(data)
    }

    fun decryptBytes(encrypted: ByteArray): ByteArray? {
        val iv = if (encrypted.size >= IV_BYTES) encrypted.sliceArray(0 until IV_BYTES) else return null
        val ct = encrypted.sliceArray(IV_BYTES until encrypted.size)
        val cipher = Cipher.getInstance(ALGO).apply {
            init(Cipher.DECRYPT_MODE, getKey(), GCMParameterSpec(TAG_BITS, iv))
        }
        return cipher.doFinal(ct)
    }
}
