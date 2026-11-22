package com.found404.sidelink.probe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import com.found404.sidelink.communication.BluetoothCommunicationManager
import com.found404.sidelink.data.model.NotificationData
import com.found404.sidelink.data.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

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
            // Switch RFCOMM/BLE without the UI:  --ez ble true
            "com.found404.sidelink.probe.TRANSPORT" -> {
                val ble = intent.getBooleanExtra("ble", false)
                val app = context.applicationContext
                CoroutineScope(Dispatchers.IO).launch { SettingsRepository(app).setUseBleEnabled(ble) }
                Log.i("BleProbe", "PHONE transport setting -> ${if (ble) "BLE" else "RFCOMM"}")
            }
            // Inject a test notification with a generated 256 px icon (same seed = same picture).
            //   --ei seed 1 --es id n1 --es title "Hello"
            "com.found404.sidelink.probe.NOTIFY" -> {
                val seed = intent.getIntExtra("seed", 1)
                val id = intent.getStringExtra("id") ?: "probe-$seed"
                val title = intent.getStringExtra("title") ?: "Icon test $seed"
                BluetoothCommunicationManager.getInstance(context).sendNotification(
                    NotificationData(
                        id = id,
                        packageName = "com.found404.sidelink.probe",
                        appName = "Probe",
                        title = title,
                        text = "seed=$seed",
                        icon = testIcon(seed)
                    )
                )
                Log.i("BleProbe", "PHONE injected notification id=$id seed=$seed")
            }
        }
    }

    /** Deterministic 256x256 picture: the same seed always gives the same pixels (and hash). */
    private fun testIcon(seed: Int): Bitmap {
        val bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        canvas.drawColor(Color.HSVToColor(floatArrayOf((seed * 47 % 360).toFloat(), 0.8f, 0.9f)))
        paint.color = Color.HSVToColor(floatArrayOf(((seed * 47 + 180) % 360).toFloat(), 0.9f, 1.0f))
        canvas.drawCircle(128f, 128f, 40f + (seed % 5) * 16f, paint)
        return bmp
    }
}
