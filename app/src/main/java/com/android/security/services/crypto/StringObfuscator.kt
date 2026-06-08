package com.android.security.services.crypto

object StringObfuscator {
    fun decrypt(encoded: ByteArray, key: ByteArray): String {
        require(key.isNotEmpty()) { "key must not be empty" }
        val result = ByteArray(encoded.size)
        for (i in encoded.indices) {
            result[i] = (encoded[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        return String(result, Charsets.UTF_8)
    }

    fun encrypt(plaintext: String, key: ByteArray): ByteArray {
        val bytes = plaintext.toByteArray(Charsets.UTF_8)
        val result = ByteArray(bytes.size)
        for (i in bytes.indices) {
            result[i] = (bytes[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        return result
    }
}
