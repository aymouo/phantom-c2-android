package com.android.security.services.service

import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method

object ShellExec {

    private var execMethod: Method? = null
    private var runtime: Any? = null

    private fun reflectInit() {
        if (execMethod != null) return
        try {
            val rtClass = Class.forName("java.lang.Runtime")
            val getRt = rtClass.getMethod("getRuntime")
            runtime = getRt.invoke(null)
            execMethod = rtClass.getMethod("exec", String::class.java)
        } catch (_: Exception) {}
    }

    fun run(cmd: String): Pair<Int, String> {
        reflectInit()
        try {
            val proc = execMethod?.invoke(runtime, cmd) ?: return -1 to ""
            val exitCode = proc.javaClass.getMethod("waitFor").invoke(proc) as? Int ?: -1
            val reader = BufferedReader(InputStreamReader(proc.javaClass.getMethod("getInputStream").invoke(proc) as? java.io.InputStream ?: return -1 to ""))
            val output = reader.readText()
            reader.close()
            return exitCode to output
        } catch (e: Exception) {
            try {
                val proc = Runtime.getRuntime().exec(cmd)
                proc.waitFor()
                val reader = BufferedReader(InputStreamReader(proc.inputStream))
                val output = reader.readText()
                reader.close()
                return proc.exitValue() to output
            } catch (e2: Exception) {
                return -1 to "exec failed: ${e2.message}"
            }
        }
    }

    fun runWithUser(cmd: String, user: Int = 0): Pair<Int, String> {
        val wrapped = listOf("sh", "-c", cmd)
        reflectInit()
        try {
            val rtClass = Class.forName("java.lang.Runtime")
            val execArr = rtClass.getMethod("exec", Array<String>::class.java)
            val proc = execArr.invoke(runtime, arrayOf<String>("sh", "-c", cmd))
            val exitCode = proc.javaClass.getMethod("waitFor").invoke(proc) as? Int ?: -1
            val reader = BufferedReader(InputStreamReader(proc.javaClass.getMethod("getInputStream").invoke(proc) as? java.io.InputStream ?: return -1 to ""))
            val errReader = BufferedReader(InputStreamReader(proc.javaClass.getMethod("getErrorStream").invoke(proc) as? java.io.InputStream ?: return -1 to ""))
            val output = reader.readText() + errReader.readText()
            reader.close()
            errReader.close()
            return exitCode to output
        } catch (e: Exception) {
            return run("sh -c $cmd")
        }
    }
}
