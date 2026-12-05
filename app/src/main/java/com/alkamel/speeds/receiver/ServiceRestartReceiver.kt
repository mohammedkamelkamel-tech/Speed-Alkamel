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
 * Triggered by AlarmManager when the app task is swiped away or killed by the system,
 * immediately restarting [SpeedLimiterVpnService] with the persisted speed limit from DataStore.
 */
class ServiceRestartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val appContext = context.applicationContext
                val store = (appContext as? AlkamelSpeedsApp)?.preferencesStore
                    ?: SpeedPreferencesStore(appContext)
                val config = store.getCurrentConfig()

                if (config.wasServiceEnabled) {
                    val prepareIntent = VpnService.prepare(appContext)
                    if (prepareIntent == null) {
                        SpeedLimiterVpnService.start(appContext)
                    } else {
                        Log.i(TAG, "VPN permission revoked; cannot restart automatically.")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error restarting SpeedLimiterVpnService: ${e.message}")
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AlkamelRestartReceiver"
        const val ACTION_RESTART_VPN = "com.alkamel.speeds.ACTION_RESTART_VPN_SERVICE"
    }
}
