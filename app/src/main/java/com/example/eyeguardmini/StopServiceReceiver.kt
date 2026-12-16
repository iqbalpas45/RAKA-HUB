package com.example.eyeguardmini

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Dipanggil dari aksi "Hentikan" pada notifikasi.
 */
class StopServiceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.getSharedPreferences(EyeGuardPrefs.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(EyeGuardPrefs.KEY_RUNNING, false)
            .apply()
        context.stopService(Intent(context, DistanceCheckService::class.java))
        EyeGuardWidgetProvider.updateAll(context)
    }
}
