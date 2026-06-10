package com.android.security.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class HideLauncherReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        if (intent?.action == MainActivity.ACTION_HIDE_LAUNCHER) {
            MainActivity.hideLauncherNow(ctx)
        }
    }
}
