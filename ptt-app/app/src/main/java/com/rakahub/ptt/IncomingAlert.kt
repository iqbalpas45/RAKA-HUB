package com.rakahub.ptt

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat

/**
 * Popup "panggilan masuk": saat anggota lain mulai bicara dan aplikasi tidak sedang dibuka,
 * tampilkan notifikasi gaya telepon. Di layar terkunci/mati ia langsung membuka IncomingActivity
 * (layar penuh); saat HP sedang dipakai ia muncul sebagai notifikasi melayang dengan tombol "Jawab".
 */
object IncomingAlert {
    private const val CHANNEL_ID = "ptt_incoming"
    const val NOTIF_ID = 2208
    private val handler = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private val cancelLater = Runnable { appCtx?.let { cancel(it) } }

    fun onState(ctx: Context, old: PttState?, s: PttState, second: Boolean = false) {
        appCtx = ctx.applicationContext
        if (!s.running) { if (!second) cancel(ctx); return }
        val startedTalking = s.talker != null && old?.talker != s.talker
        if (startedTalking) {
            handler.removeCallbacks(cancelLater)
            // Aplikasi sedang terlihat (layar bicara atau popup): cukup tampilan itu sendiri
            if (RakaPttApp.visible > 0) return
            show(ctx, s.talker!!, PttPrefs.roomLabel(PttPrefs.get(ctx), s.code), second)
        } else if (s.talker == null && old?.talker != null) {
            // Beri waktu untuk membalas sebelum notifikasi hilang
            handler.removeCallbacks(cancelLater)
            handler.postDelayed(cancelLater, 30_000L)
        }
    }

    fun cancel(ctx: Context) {
        handler.removeCallbacks(cancelLater)
        ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
    }

    @SuppressLint("MissingPermission")
    private fun show(ctx: Context, talker: String, room: String, second: Boolean) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Panggilan PTT masuk", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Popup saat anggota keluarga mulai bicara"
                    setSound(null, null) // suaranya sudah terdengar dari PTT
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 300, 200, 300)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = Intent(ctx, IncomingActivity::class.java)
            .putExtra(IncomingActivity.EXTRA_TALKER, talker)
            .putExtra(IncomingActivity.EXTRA_SECOND, second)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(ctx, 31, open, flags)
        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("$talker memanggil · $room")
            .setContentText("Ketuk Jawab untuk membalas dengan tombol PTT")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setVibrate(longArrayOf(0, 300, 200, 300))
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .addAction(R.drawable.ic_mic, "Jawab", pi)
            .setAutoCancel(true)
            .setTimeoutAfter(90_000L)
            .build()
        try { nm.notify(NOTIF_ID, n) } catch (e: SecurityException) { }
    }
}
