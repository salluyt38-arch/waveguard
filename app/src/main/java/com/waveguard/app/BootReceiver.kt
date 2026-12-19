package com.waveguard.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Bring the 24/7 floating dot back after a reboot, if Sallu left it enabled. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!PowerPrefs.dotEnabled(context)) return
        runCatching { FloatingDotService.start(context) }
            .onFailure { Log.w("WaveGuard", "Dot restart after boot blocked by Android", it) }
    }
}
