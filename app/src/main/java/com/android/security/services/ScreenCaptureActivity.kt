package com.android.security.services

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.FrameLayout

class ScreenCaptureActivity : Activity() {
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i("ScreenCapture", "onCreate")
        setContentView(FrameLayout(this).apply { setBackgroundResource(android.R.color.transparent) })
    }

    override fun onResume() {
        super.onResume()
        if (started) return
        started = true
        Log.i("ScreenCapture", "onResume — requesting capture")
        try {
            val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
            startActivityForResult(mgr.createScreenCaptureIntent(), REQ_CODE)
        } catch (e: Exception) {
            Log.e("ScreenCapture", "startActivityForResult failed", e)
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        Log.i("ScreenCapture", "onActivityResult rc=$resultCode data=${data != null}")
        if (requestCode == REQ_CODE && resultCode == RESULT_OK && data != null) {
            Log.i("ScreenCapture", "delegating to ScreenCaptureService")
            ScreenCaptureService.start(this, resultCode, data)
        }
        finish()
    }

    companion object {
        private const val REQ_CODE = 1001
    }
}