package com.android.security.services.service

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Process
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CrashEngine(
    private val ctx: Context
) : ComponentCallbacks2 {

    private var crashCount = 0
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    fun setOutput(o: Any?) {}

    fun getCrashCount(): Int = crashCount
    fun getAnrCount(): Int = 0

    fun init() {
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, ex ->
            crashCount++
            saveReport(buildCrashReport(thread, ex))
            previousHandler?.uncaughtException(thread, ex)
        }
    }

    fun start() {}

    fun stop() {}

    private fun buildCrashReport(thread: Thread, ex: Throwable): String {
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sw = StringWriter()
        sw.write("Time: ${df.format(Date())}\n")
        sw.write("PID: ${Process.myPid()}\n")
        sw.write("Thread: ${thread.name}\n")
        sw.write("Exception: ${ex.javaClass.name}: ${ex.message}\n")
        sw.write("Stack:\n")
        val pw = PrintWriter(sw)
        ex.printStackTrace(pw)
        pw.flush()
        return sw.toString()
    }

    private fun saveReport(content: String) {
        try {
            val dir = File(ctx.filesDir, "crash_reports")
            dir.mkdirs()
            File(dir, "crash_${System.currentTimeMillis()}.txt").writeText(content)
        } catch (_: Exception) {}
    }

    override fun onTrimMemory(level: Int) {}
    override fun onConfigurationChanged(newConfig: Configuration) {}
    override fun onLowMemory() {}
}
