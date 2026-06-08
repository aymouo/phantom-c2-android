package com.android.security.services.worm

import android.util.Base64

object XorCipher {

    private val defaultKey = byteArrayOf(
        0xB2.toByte(), 0x1F, 0xCC.toByte(), 0xE3.toByte(), 0x6A, 0x7E, 0x71, 0xF4.toByte(),
        0x0A, 0xC0.toByte(), 0x1D, 0x78, 0x7B, 0x4B, 0x1B, 0x15,
        0x2A, 0x2F, 0x24, 0x20, 0x33, 0x1C
    )

    fun encrypt(plaintext: String, key: ByteArray = defaultKey): String {
        val data = plaintext.toByteArray(Charsets.UTF_8)
        val result = ByteArray(data.size)
        for (i in data.indices) {
            result[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        return Base64.encodeToString(result, Base64.NO_WRAP)
    }

    fun decrypt(ciphertext: String, key: ByteArray = defaultKey): String {
        val data = Base64.decode(ciphertext, Base64.NO_WRAP)
        val result = ByteArray(data.size)
        for (i in data.indices) {
            result[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        return String(result, Charsets.UTF_8)
    }

    fun encryptInt(value: Int, key: ByteArray = defaultKey): Int {
        val k = key[value.hashCode().let { (it and 0x7FFFFFFF) % key.size }].toInt() and 0xFF
        return value xor k
    }

    fun decryptInt(value: Int, key: ByteArray = defaultKey): Int {
        return encryptInt(value, key)
    }
}
