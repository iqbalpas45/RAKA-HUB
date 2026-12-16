package com.rakahub.ptt

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.widget.RemoteViews

/**
 * Widget layar utama Raka PTT.
 * Widget tidak bisa ditahan, jadi: ketuk sekali = mulai bicara, ketuk lagi = selesai
 * (otomatis selesai setelah 45 detik). Ketuk tulisan di bawah = buka layar PTT (tahan untuk bicara).
 */
class PttWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_TAP = "com.rakahub.ptt.WIDGET_TAP"
        const val ACTION_PAUSE = "com.rakahub.ptt.WIDGET_PAUSE"
        /** MainActivity: lanjutkan room yang dijeda (koneksi mikrofon harus dimulai dari layar aplikasi). */
        const val EXTRA_RESUME = "resume_room"
        private const val MAX_TALK_MS = 45_000L
        private val handler = Handler(Looper.getMainLooper())
        private val autoStop = Runnable { PttService.releaseTalk() }

        fun refresh(ctx: Context, s: PttState = PttService.state.value) {
            val mgr = AppWidgetManager.getInstance(ctx) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, PttWidget::class.java))
            if (ids.isEmpty()) return
            mgr.updateAppWidget(ids, build(ctx, s))
        }

        private fun isPaused(ctx: Context, s: PttState) =
            !s.running && PttPrefs.get(ctx).getBoolean(PttPrefs.KEY_PAUSED, false)

        private fun build(ctx: Context, s: PttState): RemoteViews {
            val rv = RemoteViews(ctx.packageName, R.layout.widget_ptt)
            rv.setImageViewBitmap(R.id.widget_img, render(ctx, s))
            val paused = isPaused(ctx, s)
            val p = PttPrefs.get(ctx)
            val room = PttPrefs.code(p).takeIf { PttPrefs.isCodeValid(it) }?.let { PttPrefs.roomLabel(p, it) }
            val status = when {
                paused -> "⏸ dijeda"
                s.running && !s.connected -> "Menyambung…"
                !s.connected -> "Offline · ketuk untuk sambung"
                s.meTalking -> "Anda bicara · ketuk = selesai"
                s.waiting -> "Menunggu giliran…"
                s.talker != null -> "${s.talker} bicara"
                else -> "${s.members.size} online · ketuk = bicara"
            }
            rv.setTextViewText(R.id.widget_label, if (room != null) "$room · $status" else status)
            rv.setTextColor(R.id.widget_label, if (paused) 0xFFFFD60A.toInt() else 0xFFFFFFFF.toInt())
            // Saat dijeda seluruh widget berbingkai kuning, tombol Lanjut kuning penuh
            rv.setInt(R.id.widget_root, "setBackgroundResource", if (paused) R.drawable.widget_bg_paused else R.drawable.widget_bg)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val openMain = PendingIntent.getActivity(ctx, 41,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
            val tap = if (s.connected) {
                PendingIntent.getBroadcast(ctx, 42, Intent(ctx, PttWidget::class.java).setAction(ACTION_TAP), flags)
            } else openMain
            val openPopup = if (s.connected) PendingIntent.getActivity(ctx, 43,
                Intent(ctx, IncomingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags) else openMain
            rv.setOnClickPendingIntent(R.id.widget_img, tap)
            rv.setOnClickPendingIntent(R.id.widget_label, openPopup)
            // Tombol jeda / lanjut
            if (s.running) {
                rv.setTextViewText(R.id.widget_pause, "⏸ Jeda")
                rv.setTextColor(R.id.widget_pause, 0xFFFFD60A.toInt())
                rv.setInt(R.id.widget_pause, "setBackgroundResource", R.drawable.widget_btn)
                rv.setOnClickPendingIntent(R.id.widget_pause,
                    PendingIntent.getBroadcast(ctx, 44, Intent(ctx, PttWidget::class.java).setAction(ACTION_PAUSE), flags))
            } else {
                rv.setTextViewText(R.id.widget_pause, "▶ Lanjut")
                rv.setTextColor(R.id.widget_pause, if (paused) 0xFF1A1600.toInt() else 0xFF2ECC71.toInt())
                rv.setInt(R.id.widget_pause, "setBackgroundResource", if (paused) R.drawable.widget_btn_paused else R.drawable.widget_btn)
                rv.setOnClickPendingIntent(R.id.widget_pause, PendingIntent.getActivity(ctx, 45,
                    Intent(ctx, MainActivity::class.java).putExtra(EXTRA_RESUME, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags))
            }
            // Tombol layar PTT (tahan untuk bicara) atau buka aplikasi
            rv.setTextViewText(R.id.widget_open, if (s.connected) "☎ Layar PTT" else "Buka app")
            rv.setOnClickPendingIntent(R.id.widget_open, openPopup)
            return rv
        }

        /** Gambar tombol bergaya coretan sesuai keadaan PTT. */
        private fun render(ctx: Context, s: PttState): Bitmap {
            val dp = ctx.resources.displayMetrics.density
            val size = (150 * dp).toInt().coerceIn(200, 480)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val k = size / 300f
            val wait = s.waiting && !s.meTalking
            val paused = isPaused(ctx, s)
            val outerColor = when {
                paused -> 0xFFFFD60A.toInt()
                !s.connected -> 0xFF4A4A4A.toInt()
                s.meTalking -> 0xFFFF9F1C.toInt()
                wait -> 0xFFFFD60A.toInt()
                s.talker != null -> 0xFF1EA7FF.toInt()
                else -> 0xFF2ECC71.toInt()
            }
            val innerFill = when {
                s.meTalking -> 0xFF3A2A00.toInt()
                s.talker != null -> 0xFF0B2A40.toInt()
                else -> 0xFF1E1E1E.toInt()
            }
            SketchDrawable("circle", outerColor, innerFill, 5f * k, 46).apply {
                setBounds((8 * k).toInt(), (8 * k).toInt(), size - (8 * k).toInt(), size - (8 * k).toInt()); draw(c)
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
                strokeWidth = 7f * k
                color = if (s.meTalking) 0xFFFFD60A.toInt() else 0xFFFF453A.toInt()
            }
            val ms = size * 0.26f
            val mic = Sketch.path("mic", ms, ms, 7f * k, 48)
            mic.offset((size - ms) / 2f, size * 0.17f)
            c.drawPath(mic, paint)
            val word = when {
                paused -> "JEDA"
                !s.connected -> "OFFLINE"
                s.meTalking -> "BICARA"
                wait -> "TUNGGU"
                s.talker != null -> "DENGAR"
                else -> "TAP"
            }
            val ts = size * (if (word.length > 5) 0.12f else 0.16f)
            Doodle.draw(c, word, (size - Doodle.width(word, ts)) / 2f, size * 0.56f, ts, 1, null, Paint(Paint.ANTI_ALIAS_FLAG))
            return bmp
        }
    }

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        refresh(ctx)
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        if (intent.action == ACTION_PAUSE) {
            handler.removeCallbacks(autoStop)
            PttPrefs.get(ctx).edit().putBoolean(PttPrefs.KEY_PAUSED, true).apply()
            PttService.disconnect(ctx)
            refresh(ctx)
            return
        }
        if (intent.action != ACTION_TAP) return
        val s = PttService.state.value
        handler.removeCallbacks(autoStop)
        if (s.meTalking || s.waiting) {
            PttService.releaseTalk()
        } else {
            // pressTalk sendiri berbunyi "tolak" bila belum tersambung atau orang lain sedang bicara
            PttService.pressTalk()
            handler.postDelayed(autoStop, MAX_TALK_MS)
        }
        refresh(ctx)
    }
}
