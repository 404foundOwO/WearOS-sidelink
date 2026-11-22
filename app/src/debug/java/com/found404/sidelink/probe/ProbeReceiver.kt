package com.found404.sidelink.probe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug-only entry point so the BLE probe can be driven from adb:
 *   adb shell am broadcast -n com.found404.sidelink/com.found404.sidelink.probe.ProbeReceiver \
 *       -a com.found404.sidelink.probe.START --ei size 20000
 */
class ProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i("BleProbe", "PHONE receiver action=${intent.action}")
        when (intent.action) {
            "com.found404.sidelink.probe.START" ->
                BleProbeClient.start(
                    context,
                    intent.getIntExtra("size", 20_000),
                    intent.getBooleanExtra("response", false)
                )
            "com.found404.sidelink.probe.STOP" -> BleProbeClient.stop()
        }
    }
}
