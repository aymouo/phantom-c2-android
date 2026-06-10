package com.android.security.services.system

import android.content.Context
import android.content.SharedPreferences
import android.util.Log

object FCMTransport {
    private const val TAG = "FCMTransport"
    private const val PREFS_NAME = "fcm_transport"
    private const val KEY_SERVER_KEY = "fcm_server_key"
    private const val KEY_PROJECT_ID = "fcm_project_id"
    private var started = false
    private var token: String? = null
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        token = prefs?.getString("fcm_token", null) ?: "unregistered-${System.currentTimeMillis() % 100000}"
    }

    fun start(context: Context) {
        init(context)
        started = true
        Log.i(TAG, "FCM transport started")
    }

    fun stop() {
        started = false
        Log.i(TAG, "FCM transport stopped")
    }

    fun isConnected(): Boolean = started

    fun getToken(): String? {
        if (token == null) token = "unregistered-${System.currentTimeMillis() % 100000}"
        return token
    }

    fun setConfig(key: String, value: String) {
        val p = prefs ?: return
        when (key) {
            "server_key" -> p.edit().putString(KEY_SERVER_KEY, value).apply()
            "project_id" -> p.edit().putString(KEY_PROJECT_ID, value).apply()
        }
    }

    fun getServerKey(): String? = prefs?.getString(KEY_SERVER_KEY, null)
    fun getProjectId(): String? = prefs?.getString(KEY_PROJECT_ID, null)
}
