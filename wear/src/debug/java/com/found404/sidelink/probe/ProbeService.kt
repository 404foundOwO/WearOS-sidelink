package com.found404.sidelink.probe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Debug-only foreground service that hosts the BLE probe server. Wear OS freezes cached
 * background apps, which silently stops GATT callbacks; a foreground service keeps the process alive.
 */
class ProbeService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ble_probe", "BLE probe", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, "ble_probe")
            .setContentTitle("BLE probe running")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(4242, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(4242, notification)
            }
        } catch (e: Exception) {
            Log.e("BleProbe", "startForeground failed: $e")
        }
        BleProbeServer.start(this)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        BleProbeServer.stop()
        super.onDestroy()
    }
}
