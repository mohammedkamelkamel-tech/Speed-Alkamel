package com.alkamel.speeds.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import com.alkamel.speeds.AlkamelSpeedsApp
import com.alkamel.speeds.data.SpeedPreferencesStore
import com.alkamel.speeds.vpn.SpeedLimiterVpnService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Automatically starts [SpeedLimiterVpnService] immediately after device boot (including
 * Direct Boot LOCKED_BOOT_COMPLETED) if `is_limiter_enabled == true`.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != ACTION_QUICKBOOT_POWERON &&
            action != ACTION_HTC_QUICKBOOT_POWERON &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val appContext = context.applicationContext
                val store = (appContext as? AlkamelSpeedsApp)?.preferencesStore
                    ?: SpeedPreferencesStore(appContext)
                val config = store.getCurrentConfig()

                if (config.wasServiceEnabled && config.autoStartOnBoot) {
                    val prepareIntent = VpnService.prepare(appContext)
                    if (prepareIntent == null) {
                        SpeedLimiterVpnService.start(appContext)
                    } else {
                        Log.i(TAG, "VPN consent needed before auto-start on boot.")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to auto-start SpeedLimiterVpnService on boot: ${e.message}")
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AlkamelBootReceiver"
        private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        private const val ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON"
    }
}
