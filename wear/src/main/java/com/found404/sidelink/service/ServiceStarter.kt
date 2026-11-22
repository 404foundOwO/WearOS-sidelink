package com.found404.sidelink.service

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * The one way to start [WearMirrorService]. It must run as a foreground service: Wear OS freezes
 * cached background apps, which stops Bluetooth callbacks and makes the watch unreachable.
 *
 * Android only allows a foreground service to be started from the background in a few cases
 * (boot, app update, while an activity is showing, sticky restart). Callers must be one of those.
 */
object ServiceStarter {
    private const val TAG = "SidelinkServiceStarter"

    fun start(context: Context, reason: String) {
        try {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context.applicationContext, WearMirrorService::class.java)
            )
            Log.i(TAG, "start requested: $reason")
        } catch (e: Exception) {
            // Typically ForegroundServiceStartNotAllowedException when called from the background.
            Log.e(TAG, "start NOT allowed ($reason): $e")
        }
    }
}
