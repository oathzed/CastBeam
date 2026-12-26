package com.example.tv

import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.util.Log

/**
 * Automatically starts [TvCompanionService] after boot on Android TV / Shield TV devices.
 */
class TvCompanionBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val uiMode = context.getSystemService(UiModeManager::class.java)
        val isTv = uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        if (!isTv) return
        try {
            TvCompanionService.start(context)
        } catch (t: Throwable) {
            Log.w("TvCompanionBoot", "Unable to auto-start TV companion on boot", t)
        }
    }
}
