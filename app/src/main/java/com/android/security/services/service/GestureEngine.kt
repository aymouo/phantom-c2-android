package com.android.security.services.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicBoolean

object GestureEngine {

    data class GestureMacro(
        val id: String,
        val steps: List<GestureStep>,
        val loopCount: Int = 1,
        val delayMs: Long = 500
    )

    data class GestureStep(
        val x: Float,
        val y: Float,
        val durationMs: Long = 100,
        val action: String = "click" // click, longpress, swipe_start, swipe_end, scroll_down, scroll_up
    )

    private val macros = java.util.concurrent.ConcurrentHashMap<String, GestureMacro>()
    private val isRunning = AtomicBoolean(false)
    private var currentMacroId: String? = null
    private var accessibilityService: AccessibilityService? = null

    fun bindService(svc: AccessibilityService?) {
        accessibilityService = svc
    }

    fun setService(svc: AccessibilityService?) {
        accessibilityService = svc
    }

    fun registerMacro(id: String, steps: List<GestureStep>, loopCount: Int = 1, delayMs: Long = 500) {
        macros[id] = GestureMacro(id, steps, loopCount, delayMs)
    }

    fun unregisterMacro(id: String): Boolean {
        return macros.remove(id) != null
    }

    fun getMacros(): Map<String, GestureMacro> = macros.toMap()

    fun getMacro(id: String): GestureMacro? = macros[id]

    fun executeMacro(id: String, callback: ((Boolean) -> Unit)? = null): Boolean {
        val macro = macros[id] ?: return false
        val svc = accessibilityService ?: return false
        if (isRunning.get()) return false

        isRunning.set(true)
        currentMacroId = id

        Thread {
            try {
                for (loop in 0 until macro.loopCount) {
                    if (!isRunning.get()) break
                    for (step in macro.steps) {
                        if (!isRunning.get()) break
                        executeSingleStep(svc, step)
                        Thread.sleep(macro.delayMs)
                    }
                }
                isRunning.set(false)
                currentMacroId = null
                callback?.invoke(true)
            } catch (_: Exception) {
                isRunning.set(false)
                currentMacroId = null
                callback?.invoke(false)
            }
        }.apply {
            name = "gesture-macro-$id"
            isDaemon = true
            start()
        }

        return true
    }

    fun stopMacro() {
        isRunning.set(false)
        currentMacroId = null
    }

    fun isMacroRunning(): Boolean = isRunning.get()

    fun getCurrentMacroId(): String? = currentMacroId

    fun click(x: Float, y: Float): Boolean {
        val svc = accessibilityService ?: return false
        return executeSingleStep(svc, GestureStep(x, y, 100, "click"))
    }

    fun longPress(x: Float, y: Float): Boolean {
        val svc = accessibilityService ?: return false
        return executeSingleStep(svc, GestureStep(x, y, 1000, "longpress"))
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300): Boolean {
        val svc = accessibilityService ?: return false
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        return svc.dispatchGesture(gesture, null, null)
    }

    fun scrollDown(): Boolean {
        val svc = accessibilityService ?: return false
        val display = svc.resources.displayMetrics
        val x = display.widthPixels / 2f
        return swipe(x, display.heightPixels * 0.7f, x, display.heightPixels * 0.3f, 200)
    }

    fun scrollUp(): Boolean {
        val svc = accessibilityService ?: return false
        val display = svc.resources.displayMetrics
        val x = display.widthPixels / 2f
        return swipe(x, display.heightPixels * 0.3f, x, display.heightPixels * 0.7f, 200)
    }

    fun findAndClick(text: String): Boolean {
        val svc = accessibilityService ?: return false
        val root = svc.rootInActiveWindow ?: return false
        val nodes = findNodesByText(root, text)
        if (nodes.isEmpty()) return false
        val node = nodes.first()
        val rect = Rect()
        node.getBoundsInScreen(rect)
        node.recycle()
        return click(rect.centerX().toFloat(), rect.centerY().toFloat())
    }

    fun getTextOnScreen(): String {
        val svc = accessibilityService ?: return ""
        val root = svc.rootInActiveWindow ?: return ""
        val sb = StringBuilder()
        collectText(root, sb)
        root.recycle()
        return sb.toString()
    }

    fun getStatusReport(): String {
        return ":point_up_2: **Gesture Engine**\n" +
                "Running: ${isRunning.get()}\n" +
                "Current macro: ${currentMacroId ?: "none"}\n" +
                "Saved macros: ${macros.size}\n" +
                "Service bound: ${accessibilityService != null}"
    }

    private fun executeSingleStep(svc: AccessibilityService, step: GestureStep): Boolean {
        return try {
            when (step.action) {
                "click" -> {
                    val path = Path().apply { moveTo(step.x, step.y) }
                    val gesture = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(path, 0, step.durationMs))
                        .build()
                    svc.dispatchGesture(gesture, null, null)
                    true
                }
                "longpress" -> {
                    val path = Path().apply { moveTo(step.x, step.y) }
                    val gesture = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(path, 0, step.durationMs))
                        .build()
                    svc.dispatchGesture(gesture, null, null)
                    true
                }
                "swipe_start" -> true // No-op, swipe_end completes it
                "swipe_end" -> true
                "scroll_down" -> scrollDown()
                "scroll_up" -> scrollUp()
                else -> false
            }
        } catch (_: Exception) { false }
    }

    private fun findNodesByText(root: AccessibilityNodeInfo, text: String): List<AccessibilityNodeInfo> {
        val results = mutableListOf<AccessibilityNodeInfo>()
        if (root.text?.toString()?.contains(text, ignoreCase = true) == true) {
            results.add(root)
        }
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            results.addAll(findNodesByText(child, text))
        }
        return results
    }

    private fun collectText(node: AccessibilityNodeInfo, sb: StringBuilder) {
        if (node.text != null) {
            sb.appendLine(node.text)
        }
        if (node.contentDescription != null) {
            sb.appendLine(node.contentDescription)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectText(child, sb)
            child.recycle()
        }
    }
}
