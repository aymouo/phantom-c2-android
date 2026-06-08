package com.android.security.services.worm

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedQueue

class TaskQueue(
    private val scope: CoroutineScope,
    private val interTaskDelayMs: Long = 15_000L,
    private val maxQueueSize: Int = 20
) {
    data class TaskItem(
        val id: String,
        val priority: Int,
        val block: suspend () -> Unit
    )

    private val queue = ConcurrentLinkedQueue<TaskItem>()
    private var processingJob: Job? = null
    private var currentTaskId: String? = null

    fun enqueue(id: String, priority: Int, block: suspend () -> Unit) {
        synchronized(queue) {
            if (queue.size >= maxQueueSize) {
                val lowest = queue.minByOrNull { it.priority }
                if (lowest != null && lowest.priority < priority) {
                    queue.remove(lowest)
                } else {
                    return
                }
            }
            queue.add(TaskItem(id, priority, block))
        }
        ensureProcessing()
    }

    fun remove(id: String) {
        synchronized(queue) {
            queue.removeAll { it.id == id }
        }
    }

    fun clear() { synchronized(queue) { queue.clear() } }

    fun getQueuedCount(): Int = synchronized(queue) { queue.size }
    fun getCurrentTask(): String? = currentTaskId
    fun isRunning(): Boolean = processingJob?.isActive == true

    private fun ensureProcessing() {
        if (processingJob?.isActive != true) {
            processingJob = scope.launch(Dispatchers.Default) {
                while (isActive) {
                    val item = synchronized(queue) { queue.poll() } ?: break
                    currentTaskId = item.id
                    try {
                        item.block()
                    } catch (_: Exception) {}
                    currentTaskId = null
                    delay(interTaskDelayMs)
                }
                processingJob = null
            }
        }
    }

    fun stop() {
        synchronized(queue) { queue.clear() }
        processingJob?.cancel()
        processingJob = null
        currentTaskId = null
    }
}
