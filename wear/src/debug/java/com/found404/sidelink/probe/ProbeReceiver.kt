package com.found404.sidelink.probe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug-only entry point so the BLE probe can be driven from adb:
 *   adb shell am broadcast -n com.found404.sidelink/com.found404.sidelink.probe.ProbeReceiver -a com.found404.sidelink.probe.START
 */
class ProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i("BleProbe", "WATCH receiver action=${intent.action}")
        when (intent.action) {
            "com.found404.sidelink.probe.START" -> try {
                context.startForegroundService(Intent(context, ProbeService::class.java))
            } catch (e: Exception) {
                Log.e("BleProbe", "cannot start foreground service from receiver: $e")
            }
            "com.found404.sidelink.probe.STOP" -> context.stopService(Intent(context, ProbeService::class.java))
        }
    }
}
