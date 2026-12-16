package com.example.eyeguardmini

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat

/**
 * Widget layar utama: status, jarak blokir aktif, dan tombol Mulai / Hentikan.
 */
class EyeGuardWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        appWidgetIds.forEach { id ->
            appWidgetManager.updateAppWidget(id, buildViews(context))
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_WIDGET_START -> startFromWidget(context)
            ACTION_WIDGET_STOP -> stopFromWidget(context)
            else -> super.onReceive(context, intent)
        }
    }

    private fun startFromWidget(context: Context) {
        val cameraGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        val overlayGranted = Settings.canDrawOverlays(context)

        if (!cameraGranted || !overlayGranted) {
            openApp(context, autoStart = true)
            return
        }

        val intent = Intent(context, DistanceCheckService::class.java).apply {
            action = DistanceCheckService.ACTION_START
        }
        try {
            ContextCompat.startForegroundService(context, intent)
            context.getSharedPreferences(EyeGuardPrefs.PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(EyeGuardPrefs.KEY_RUNNING, true)
                .putBoolean(EyeGuardPrefs.KEY_AUTO_START, true)
                .apply()
        } catch (e: Exception) {
            // Android 12+ menolak FGS dari latar belakang; buka aplikasi agar start sah
            openApp(context, autoStart = true)
        }
        updateAll(context)
    }

    private fun stopFromWidget(context: Context) {
        context.stopService(Intent(context, DistanceCheckService::class.java))
        context.getSharedPreferences(EyeGuardPrefs.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(EyeGuardPrefs.KEY_RUNNING, false)
            .putBoolean(EyeGuardPrefs.KEY_AUTO_START, false)
            .apply()
        updateAll(context)
    }

    private fun openApp(context: Context, autoStart: Boolean) {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (autoStart) intent.putExtra(MainActivity.EXTRA_AUTOSTART, true)
        context.startActivity(intent)
    }

    companion object {
        const val ACTION_WIDGET_START = "com.example.eyeguardmini.widget.START"
        const val ACTION_WIDGET_STOP = "com.example.eyeguardmini.widget.STOP"

        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(
                ComponentName(context, EyeGuardWidgetProvider::class.java)
            )
            if (ids == null || ids.isEmpty()) return
            val views = buildViews(context)
            ids.forEach { manager.updateAppWidget(it, views) }
        }

        private fun buildViews(context: Context): RemoteViews {
            val prefs = context.getSharedPreferences(EyeGuardPrefs.PREFS, Context.MODE_PRIVATE)
            val running = prefs.getBoolean(EyeGuardPrefs.KEY_RUNNING, false)
            val distanceCm = prefs.getInt(
                EyeGuardPrefs.KEY_DISTANCE_CM,
                EyeGuardPrefs.DEFAULT_DISTANCE_CM
            )

            val views = RemoteViews(context.packageName, R.layout.widget_eyeguard)
            val accent = ContextCompat.getColor(
                context,
                if (running) R.color.status_on else R.color.status_off
            )

            views.setTextViewText(
                R.id.widgetStatus,
                context.getString(
                    if (running) R.string.widget_status_on else R.string.widget_status_off
                )
            )
            views.setTextColor(R.id.widgetStatus, accent)
            views.setTextColor(R.id.widgetDot, accent)
            views.setTextViewText(
                R.id.widgetDistance,
                context.getString(R.string.widget_distance, distanceCm)
            )

            views.setViewVisibility(
                R.id.widgetStart,
                if (running) View.GONE else View.VISIBLE
            )
            views.setViewVisibility(
                R.id.widgetStop,
                if (running) View.VISIBLE else View.GONE
            )

            views.setOnClickPendingIntent(
                R.id.widgetStart,
                broadcast(context, ACTION_WIDGET_START, 101)
            )
            views.setOnClickPendingIntent(
                R.id.widgetStop,
                broadcast(context, ACTION_WIDGET_STOP, 102)
            )

            val openApp = PendingIntent.getActivity(
                context,
                103,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widgetStatus, openApp)
            views.setOnClickPendingIntent(R.id.widgetDot, openApp)
            views.setOnClickPendingIntent(R.id.widgetDistance, openApp)
            return views
        }

        private fun broadcast(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, EyeGuardWidgetProvider::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
