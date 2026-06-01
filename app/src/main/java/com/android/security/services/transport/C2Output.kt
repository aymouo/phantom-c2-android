package com.android.security.services.transport

import com.android.security.services.system.DiscordEmbed

interface C2Output {
    fun sendMsg(text: String)
    fun sendMsgAwait(text: String): String?
    fun sendEmbed(content: String, embed: DiscordEmbed)
    fun sendFile(text: String, fileName: String, fileBytes: ByteArray)
    fun sendLargeOutput(prefix: String, content: String)
    fun editMsg(messageId: String, newText: String)
    fun editEmbed(messageId: String, content: String, embed: DiscordEmbed)
    fun deleteMsg(messageId: String)
    suspend fun sendFileAwait(text: String, fileName: String, fileBytes: ByteArray): String?
    fun getDeviceSuffix(): String
    fun getUptime(): Long = 0L
    fun isConnected(): Boolean = false
    fun getChannelId(): String? = null
}
