package com.pixia.litertserver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * BroadcastReceiver qui demarre automatiquement le service LiteRT au boot.
 * Controlable via le setting "autoStartOnBoot" dans SettingsManager.
 */
class BootReceiver : BroadcastReceiver() {
    private val TAG = "BootReceiver"

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val settings = SettingsManager(context)
            if (settings.autoStartOnBoot) {
                Log.i(TAG, "Auto-start: lancement du service LiteRT au boot...")
                LogBuffer.info(TAG, "Demarrage automatique au boot")
                val serviceIntent = Intent(context, LiteRTService::class.java).apply {
                    action = LiteRTService.ACTION_START
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
            } else {
                Log.i(TAG, "Auto-start desactive, service non demarre.")
            }
        }
    }
}
