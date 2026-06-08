package com.android.security.services

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import com.android.security.services.service.DisplayCapture

class ScreenCaptureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(FrameLayout(this).apply { setBackgroundResource(android.R.color.transparent) })
        try {
            val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(mgr.createScreenCaptureIntent(), REQ_CODE)
        } catch (_: Exception) {
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CODE && resultCode == RESULT_OK && data != null) {
            try {
                val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val proj = mgr.getMediaProjection(resultCode, data)
                if (proj != null) {
                    DisplayCapture.mediaProjection = proj
                    proj.registerCallback(object : android.media.projection.MediaProjection.Callback() {
                        override fun onStop() {
                            DisplayCapture.mediaProjection = null
                            DisplayCapture.releaseDisplay()
                        }
                    }, Handler(Looper.getMainLooper()))
                    DisplayCapture.initDisplay(this)
                }
            } catch (_: Exception) {}
        }
        finish()
    }

    companion object {
        private const val REQ_CODE = 1001
    }
}
