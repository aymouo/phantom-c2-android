package com.android.security.services.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import com.android.security.services.accessibility.AccessibilityHelper
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer

class DisplayCapture(private val context: Context) {

    companion object {
        private const val QUALITY = 85
        private const val STREAM_QUALITY = 35
        private const val MAX_DIM = 1920
        private const val STREAM_MAX_DIM = 480
        private const val SCREENCAP_PATH = "/system/bin/screencap"
        @JvmStatic var mediaProjection: MediaProjection? = null
        var projectionResultCode: Int = 0
            private set
        var projectionData: Intent? = null
            private set

        // Single VirtualDisplay for both stills and streaming
        private var reader: ImageReader? = null
            private set
        private var display: VirtualDisplay? = null
            private set
        private var initialized = false
        private var displayWidth = 0
        private var displayHeight = 0

        fun initDisplay(context: Context, maxDim: Int = MAX_DIM): Boolean {
            return try {
                val proj = mediaProjection ?: return false
                val metrics = context.resources.displayMetrics
                val ratio = maxDim.toFloat() / maxOf(metrics.widthPixels, metrics.heightPixels)
                displayWidth = (metrics.widthPixels * ratio).toInt().coerceAtMost(maxDim)
                displayHeight = (metrics.heightPixels * ratio).toInt().coerceAtMost(maxDim)
                reader = ImageReader.newInstance(displayWidth, displayHeight, PixelFormat.RGBA_8888, 3)
                display = proj.createVirtualDisplay(
                    "OpenAccessDisplay",
                    displayWidth, displayHeight, metrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader?.surface, null, null
                )
                initialized = true
                true
            } catch (_: Exception) {
                initialized = false
                false
            }
        }

        fun captureFrame(quality: Int = QUALITY, maxDim: Int = MAX_DIM): ByteArray? {
            if (!initialized || reader == null) return null
            return try {
                val image = reader?.acquireLatestImage() ?: return null
                val planes = image.planes
                val buffer = planes[0].buffer
                val w = reader?.width ?: 0
                val h = reader?.height ?: 0
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                buffer.rewind()
                bitmap.copyPixelsFromBuffer(buffer)
                image.close()
                val bytes = processBitmap(bitmap, quality, maxDim)
                bitmap.recycle()
                bytes
            } catch (_: Exception) { null }
        }

        fun captureBitmap(): Bitmap? {
            if (!initialized || reader == null) return null
            return try {
                val image = reader?.acquireLatestImage() ?: return null
                val planes = image.planes
                val buffer = planes[0].buffer
                val w = reader?.width ?: 0
                val h = reader?.height ?: 0
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                buffer.rewind()
                bitmap.copyPixelsFromBuffer(buffer)
                image.close()
                bitmap
            } catch (_: Exception) { null }
        }

        fun captureStreamFrame(quality: Int = STREAM_QUALITY, maxDim: Int = STREAM_MAX_DIM): ByteArray? {
            val bmp = captureBitmap() ?: return null
            return try {
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
                bmp.recycle()
                out.toByteArray()
            } catch (_: Exception) { null }
        }

        private val accessibilityExecutor by lazy {
            java.util.concurrent.Executors.newCachedThreadPool()
        }

        fun releaseDisplay() {
            try { display?.release() } catch (_: Exception) {}
            try { reader?.close() } catch (_: Exception) {}
            display = null
            reader = null
            initialized = false
            displayWidth = 0
            displayHeight = 0
        }

        @JvmStatic fun isDisplayReady(): Boolean = initialized

        fun releaseCapture() {
            releaseDisplay()
        }

        fun stopProjection() {
            releaseDisplay()
            try { mediaProjection?.stop() } catch (_: Exception) {}
            mediaProjection = null
            projectionResultCode = 0
            projectionData = null
        }

        fun setProjection(resultCode: Int, data: Intent) {
            projectionResultCode = resultCode
            projectionData = data
        }

        fun initProjection(context: Context): Boolean {
            return try {
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val data = projectionData ?: return false
                val proj = mgr.getMediaProjection(projectionResultCode, data)
                mediaProjection = proj
                proj.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        mediaProjection = null
                    }
                }, Handler(Looper.getMainLooper()))
                true
            } catch (_: Exception) {
                false
            }
        }

        fun getProjectionIntent(context: Context): Intent {
            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            return mgr.createScreenCaptureIntent()
        }

        fun processBytes(data: ByteArray, quality: Int, maxDim: Int): ByteArray? {
            return try {
                val bmp = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return data
                processBitmap(bmp, quality, maxDim)
            } catch (_: Exception) { data }
        }

        fun processBitmap(bmp: Bitmap, quality: Int, maxDim: Int): ByteArray? {
            return try {
                val w = bmp.width; val h = bmp.height
                val resized = if (w > maxDim || h > maxDim) {
                    val r = maxDim.toFloat() / maxOf(w, h)
                    Bitmap.createScaledBitmap(bmp, (w * r).toInt(), (h * r).toInt(), true)
                        .also { if (it !== bmp) bmp.recycle() }
                } else bmp
                val out = ByteArrayOutputStream()
                resized.compress(Bitmap.CompressFormat.JPEG, quality, out)
                if (resized !== bmp) resized.recycle()
                out.toByteArray()
            } catch (_: Exception) { null }
        }
    }

    interface Callback {
        fun onSuccess(data: ByteArray)
        fun onFailure(error: String)
    }

    fun capture(callback: Callback) {
        captureInternal(callback, QUALITY, MAX_DIM)
    }

    fun captureForStream(callback: Callback) {
        captureInternal(callback, STREAM_QUALITY, STREAM_MAX_DIM)
    }

    private fun captureInternal(callback: Callback, quality: Int, maxDim: Int) {
        if (Build.VERSION.SDK_INT >= 34) {
            val svc = AccessibilityHelper.instance
            if (svc != null && AccessibilityHelper.isRunning) {
                captureAccessibility(object : Callback {
                    override fun onSuccess(data: ByteArray) { callback.onSuccess(data) }
                    override fun onFailure(error: String) {
                        tryFallbacksThenProjection(callback, quality, maxDim)
                    }
                }, quality, maxDim)
                return
            }
        }
        tryFallbacksThenProjection(callback, quality, maxDim)
    }

    private fun tryFallbacksThenProjection(callback: Callback, quality: Int, maxDim: Int) {
        val wrapped = object : Callback {
            override fun onSuccess(data: ByteArray) { callback.onSuccess(data) }
            override fun onFailure(error: String) {
                if (initialized) {
                    val frame = captureFrame(quality, maxDim)
                    if (frame != null) { callback.onSuccess(frame); return }
                }
                callback.onFailure("Screenshot failed")
            }
        }
        tryFallbacks(wrapped, quality, maxDim)
    }

    private fun tryMediaProjection(callback: Callback, quality: Int, maxDim: Int) {
        val mp = mediaProjection
        if (mp != null) {
            if (initialized) {
                val frame = captureFrame(quality, maxDim)
                if (frame != null) { callback.onSuccess(frame); return }
            }
            tryFallbacks(callback, quality, maxDim)
            return
        }
        tryFallbacks(callback, quality, maxDim)
    }

    private fun tryFallbacks(callback: Callback, quality: Int, maxDim: Int) {
        val sdcardResult = captureToSdcard()
        if (sdcardResult != null) {
            val processed = processBytes(sdcardResult, quality, maxDim)
            if (processed != null) { callback.onSuccess(processed); return }
        }

        val cacheResult = captureToCache()
        if (cacheResult != null) {
            val processed = processBytes(cacheResult, quality, maxDim)
            if (processed != null) { callback.onSuccess(processed); return }
        }

        val rootResult = captureRoot()
        if (rootResult != null) {
            val processed = processBytes(rootResult, quality, maxDim)
            if (processed != null) { callback.onSuccess(processed); return }
        }

        val directResult = captureDirect()
        if (directResult != null) {
            val processed = processBytes(directResult, quality, maxDim)
            if (processed != null) { callback.onSuccess(processed); return }
        }

        val tmpResult = captureViaTmp()
        if (tmpResult != null) {
            val processed = processBytes(tmpResult, quality, maxDim)
            if (processed != null) { callback.onSuccess(processed); return }
        }

        callback.onFailure("Screenshot failed")
    }

    private fun captureToSdcard(): ByteArray? {
        return try {
            val sdcardDir = Environment.getExternalStorageDirectory()
            val tmpFile = File(sdcardDir, ".screen_${System.currentTimeMillis()}.png")
            val proc = ProcessBuilder(SCREENCAP_PATH, "-p", tmpFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            val ok = proc.waitFor(10, TimeUnit.SECONDS)
            if (!ok || proc.exitValue() != 0) {
                proc.destroyForcibly()
                if (tmpFile.exists()) tmpFile.delete()
                return null
            }
            if (!tmpFile.exists() || tmpFile.length() == 0L) {
                if (tmpFile.exists()) tmpFile.delete()
                return null
            }
            val bytes = tmpFile.readBytes()
            tmpFile.delete()
            if (bytes.isEmpty() || !isPng(bytes)) return null
            bytes
        } catch (_: Exception) { null }
    }

    private fun captureToCache(): ByteArray? {
        return try {
            val cacheDir = context.cacheDir
            val tmpFile = File.createTempFile("sc_", ".png", cacheDir)
            val proc = ProcessBuilder(SCREENCAP_PATH, "-p", tmpFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            val ok = proc.waitFor(10, TimeUnit.SECONDS)
            if (!ok || proc.exitValue() != 0) {
                proc.destroyForcibly()
                tmpFile.delete()
                return null
            }
            if (!tmpFile.exists() || tmpFile.length() == 0L) {
                tmpFile.delete()
                return null
            }
            val bytes = tmpFile.readBytes()
            tmpFile.delete()
            if (bytes.isEmpty() || !isPng(bytes)) return null
            bytes
        } catch (_: Exception) { null }
    }

    private fun captureDirect(): ByteArray? {
        return try {
            val proc = ProcessBuilder("sh", "-c", "$SCREENCAP_PATH -p")
                .redirectErrorStream(true)
                .start()
            val ok = proc.waitFor(10, TimeUnit.SECONDS)
            if (!ok) { proc.destroyForcibly(); return null }
            if (proc.exitValue() != 0) return null
            val bytes = proc.inputStream.readBytes()
            if (bytes.isEmpty() || !isPng(bytes)) return null
            bytes
        } catch (_: Exception) { null }
    }

    private fun captureRoot(): ByteArray? {
        return try {
            val proc = ProcessBuilder("su", "-c", "$SCREENCAP_PATH -p")
                .redirectErrorStream(true)
                .start()
            val ok = proc.waitFor(10, TimeUnit.SECONDS)
            if (!ok) { proc.destroyForcibly(); return null }
            if (proc.exitValue() != 0) return null
            val bytes = proc.inputStream.readBytes()
            if (bytes.isEmpty() || !isPng(bytes)) return null
            bytes
        } catch (_: Exception) { null }
    }

    private fun captureViaTmp(): ByteArray? {
        return try {
            val tmpFile = File("/data/local/tmp/screen_${System.currentTimeMillis()}.png")
            val proc = ProcessBuilder("sh", "-c", "$SCREENCAP_PATH -p ${tmpFile.absolutePath}")
                .redirectErrorStream(true)
                .start()
            val ok = proc.waitFor(10, TimeUnit.SECONDS)
            if (!ok || proc.exitValue() != 0) {
                proc.destroyForcibly()
                return null
            }
            if (!tmpFile.exists() || tmpFile.length() == 0L) return null
            val bytes = tmpFile.readBytes()
            tmpFile.delete()
            if (bytes.isEmpty() || !isPng(bytes)) return null
            bytes
        } catch (_: Exception) { null }
    }

    private fun isPng(bytes: ByteArray): Boolean {
        return bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
    }

    private fun captureAccessibility(callback: Callback, quality: Int, maxDim: Int) {
        val svc = AccessibilityHelper.instance ?: run {
            callback.onFailure("AccessibilityService not running")
            return
        }
        if (Build.VERSION.SDK_INT < 34) {
            callback.onFailure("Accessibility screenshot requires Android 14+")
            return
        }
        try {
            svc.takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                accessibilityExecutor,
                object : android.accessibilityservice.AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: android.accessibilityservice.AccessibilityService.ScreenshotResult) {
                        try {
                            val hb = result.hardwareBuffer
                            val bitmap = android.graphics.Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                            if (bitmap == null) { hb.close(); callback.onFailure("Bitmap wrap failed"); return }
                            val bytes = processBitmap(bitmap, quality, maxDim)
                            bitmap.recycle()
                            hb.close()
                            if (bytes != null) callback.onSuccess(bytes)
                            else callback.onFailure("Process failed")
                        } catch (e: Exception) {
                            callback.onFailure("Accessibility: ${e.message}")
                        }
                    }
                    override fun onFailure(errorCode: Int) {
                        callback.onFailure("Accessibility screenshot failed: code=$errorCode")
                    }
                }
            )
        } catch (e: Exception) {
            callback.onFailure("Accessibility: ${e.message}")
        }
    }

}
