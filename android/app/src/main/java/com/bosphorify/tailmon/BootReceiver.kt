package com.bosphorify.tailmon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Restarts the service after a reboot or an app update, if the user had it on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (!Prefs.enabled(ctx) || !Prefs.bootStart(ctx)) return
        try {
            MonitorService.start(ctx)
        } catch (e: Exception) {
            Log.w("Tailmon", "could not start after ${intent.action}", e)
        }
    }
}
