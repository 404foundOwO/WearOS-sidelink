package com.found404.sidelink.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Brings the watch service back when nothing else would: after the watch boots, and after the app
 * is updated or reinstalled (which leaves it stopped until the user opens it). Android exempts
 * both broadcasts from the background foreground-service restriction.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> ServiceStarter.start(context, intent.action ?: "boot")
        }
    }
}
