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
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.RemoteViews
import java.util.Calendar
import java.util.Locale

/**
 * Widget layar utama Raka PTT: dua tombol bicara (room A = room utama, room B = room kedua)
 * dan satu ikon jeda/lanjut kecil.
 * Widget tidak bisa ditahan, jadi: ketuk sekali = mulai bicara, ketuk lagi = selesai
 * (otomatis selesai setelah 45 detik).
 */
class PttWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_TAP = "com.rakahub.ptt.WIDGET_TAP"
        const val ACTION_PAUSE = "com.rakahub.ptt.WIDGET_PAUSE"
        const val EXTRA_SLOT_B = "slot_b"
        /** MainActivity: lanjutkan room yang dijeda (bila izin belum lengkap). */
        const val EXTRA_RESUME = "resume_room"
        /** MainActivity: buka pilihan room kedua untuk tombol B. */
        const val EXTRA_PICK_SECOND = "pick_second"
        private const val MAX_TALK_MS = 45_000L
        private val handler = Handler(Looper.getMainLooper())
        private val autoStop = Runnable { PttService.releaseTalk() }

        @Suppress("UNUSED_PARAMETER")
        fun refresh(ctx: Context, ignored: PttState? = null) {
            val mgr = AppWidgetManager.getInstance(ctx) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, PttWidget::class.java))
            if (ids.isEmpty()) return
            mgr.updateAppWidget(ids, build(ctx))
        }

        private fun isPaused(ctx: Context, a: PttState) =
            !a.running && PttPrefs.get(ctx).getBoolean(PttPrefs.KEY_PAUSED, false)

        private fun build(ctx: Context): RemoteViews {
            val p = PttPrefs.get(ctx)
            val a = PttService.state.value
            val b = PttService.second.value
            val rv = RemoteViews(ctx.packageName, R.layout.widget_ptt)
            val paused = isPaused(ctx, a)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val openMain = PendingIntent.getActivity(ctx, 41,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)

            val codeA = PttPrefs.code(p).takeIf { PttPrefs.isCodeValid(it) }
            val codeB = PttPrefs.second(p).takeIf { it.isNotEmpty() }
            val nameA = codeA?.let { PttPrefs.roomLabel(p, it) } ?: "Room A"
            val nameB = codeB?.let { PttPrefs.roomLabel(p, it) }

            // Judul: siapa yang bicara di room mana, atau petunjuk singkat
            val label = when {
                paused -> "⏸ Dijeda · ketuk ▶ untuk lanjut"
                a.meTalking -> "Anda bicara ke $nameA · ketuk = selesai"
                b.meTalking -> "Anda bicara ke $nameB · ketuk = selesai"
                a.talker != null -> "$nameA · ${a.talker} bicara"
                b.talker != null -> "$nameB · ${b.talker} bicara"
                a.running && !a.connected -> "Menyambung…"
                !a.running -> "Offline · ketuk ▶ untuk sambung"
                else -> "Ketuk room = bicara"
            }
            rv.setTextViewText(R.id.widget_label, label)
            rv.setTextColor(R.id.widget_label, when {
                paused -> 0xFFFFD60A.toInt()
                a.talker != null || b.talker != null -> 0xFF1EA7FF.toInt()
                else -> 0xFFFFFFFF.toInt()
            })
            rv.setInt(R.id.widget_root, "setBackgroundResource", if (paused) R.drawable.widget_bg_paused else R.drawable.widget_bg)

            // Tombol A (room utama)
            rv.setImageViewBitmap(R.id.widget_img, render(ctx, a, "A", 0xFFFF9F1C.toInt(), paused))
            rv.setTextViewText(R.id.widget_name_a, nameA)
            rv.setTextColor(R.id.widget_name_a, nameColor(a, paused))
            rv.setTextViewText(R.id.widget_sub_a, sub(a, paused))
            rv.setOnClickPendingIntent(R.id.widget_cell_a,
                if (a.connected) PendingIntent.getBroadcast(ctx, 42,
                    Intent(ctx, PttWidget::class.java).setAction(ACTION_TAP), flags)
                else openMain)

            // Tombol B (room kedua) atau ajakan memilihnya
            if (nameB == null) {
                rv.setImageViewBitmap(R.id.widget_img_b, renderAdd(ctx))
                rv.setTextViewText(R.id.widget_name_b, "Room B")
                rv.setTextColor(R.id.widget_name_b, 0xFF8F8F8F.toInt())
                rv.setTextViewText(R.id.widget_sub_b, "ketuk untuk pilih")
                rv.setOnClickPendingIntent(R.id.widget_cell_b, PendingIntent.getActivity(ctx, 47,
                    Intent(ctx, MainActivity::class.java).putExtra(EXTRA_PICK_SECOND, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags))
            } else {
                rv.setImageViewBitmap(R.id.widget_img_b, render(ctx, b, "B", 0xFF1EA7FF.toInt(), paused))
                rv.setTextViewText(R.id.widget_name_b, nameB)
                rv.setTextColor(R.id.widget_name_b, nameColor(b, paused))
                rv.setTextViewText(R.id.widget_sub_b, sub(b, paused))
                rv.setOnClickPendingIntent(R.id.widget_cell_b,
                    if (b.connected) PendingIntent.getBroadcast(ctx, 46,
                        Intent(ctx, PttWidget::class.java).setAction(ACTION_TAP).putExtra(EXTRA_SLOT_B, true), flags)
                    else openMain)
            }
            rv.setViewVisibility(R.id.widget_cell_b, View.VISIBLE)

            // Pemakaian bandwidth server (Render) bulan ini
            val u = PttPrefs.usage(p)?.takeIf { it.limit > 0 && System.currentTimeMillis() < it.reset }
            if (u == null) {
                rv.setViewVisibility(R.id.widget_usage, View.GONE)
            } else {
                val frac = (u.used.toDouble() / u.limit).coerceIn(0.0, 1.0)
                val (bar, text) = when {
                    frac >= 0.9 -> 0xFFE24B4A.toInt() to 0xFFF09595.toInt()
                    frac >= 0.7 -> 0xFFEF9F27.toInt() to 0xFFFAC775.toInt()
                    else -> 0xFF97C459.toInt() to 0xFFBDBDBD.toInt()
                }
                rv.setTextViewText(R.id.widget_usage_text, usageText(u))
                rv.setTextColor(R.id.widget_usage_text, text)
                rv.setImageViewBitmap(R.id.widget_usage_bar, renderBar(ctx, frac, bar))
                rv.setViewVisibility(R.id.widget_usage, View.VISIBLE)
            }

            // Ikon jeda / lanjut: keduanya langsung dari widget
            if (a.running) {
                rv.setTextViewText(R.id.widget_pause, "⏸")
                rv.setTextColor(R.id.widget_pause, 0xFFFFD60A.toInt())
                rv.setInt(R.id.widget_pause, "setBackgroundResource", R.drawable.widget_btn)
                rv.setOnClickPendingIntent(R.id.widget_pause,
                    PendingIntent.getBroadcast(ctx, 44, Intent(ctx, PttWidget::class.java).setAction(ACTION_PAUSE), flags))
            } else {
                rv.setTextViewText(R.id.widget_pause, "▶")
                rv.setTextColor(R.id.widget_pause, if (paused) 0xFF1A1600.toInt() else 0xFF2ECC71.toInt())
                rv.setInt(R.id.widget_pause, "setBackgroundResource", if (paused) R.drawable.widget_btn_paused else R.drawable.widget_btn)
                rv.setOnClickPendingIntent(R.id.widget_pause, PendingIntent.getActivity(ctx, 45,
                    Intent(ctx, WidgetActionActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION), flags))
            }
            return rv
        }

        private fun nameColor(s: PttState, paused: Boolean): Int = when {
            paused || !s.connected -> 0xFF8F8F8F.toInt()
            s.talker != null -> 0xFF1EA7FF.toInt()
            s.meTalking -> 0xFFFF9F1C.toInt()
            else -> 0xFF2ECC71.toInt()
        }

        private fun sub(s: PttState, paused: Boolean): String = when {
            paused -> "dijeda"
            s.meTalking -> "Anda bicara"
            s.waiting -> "menunggu giliran"
            s.talker != null -> "${s.talker} bicara"
            s.running && !s.connected -> "menyambung…"
            !s.running -> "offline"
            else -> "${s.members.size} online"
        }

        private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "Mei", "Jun", "Jul", "Agu", "Sep", "Okt", "Nov", "Des")
        private val ID = Locale.forLanguageTag("id-ID")

        private fun fmtBytes(bytes: Long): String = when {
            bytes >= 100_000_000L -> String.format(ID, "%.1f GB", bytes / 1e9)
            bytes >= 1_000_000L -> String.format(ID, "%d MB", bytes / 1_000_000L)
            else -> String.format(ID, "%d KB", bytes / 1_000L)
        }

        /** Mis. "Server 1,2 / 5 GB · reset 1 Jan" (≈ bila perkiraan server sendiri). */
        private fun usageText(u: PttPrefs.Usage): String {
            val cal = Calendar.getInstance().apply { timeInMillis = u.reset }
            val limit = String.format(ID, "%.0f GB", u.limit / 1e9)
            val approx = if (u.estimate) "≈" else ""
            return "Server $approx${fmtBytes(u.used)} / $limit · reset ${cal.get(Calendar.DAY_OF_MONTH)} ${MONTHS[cal.get(Calendar.MONTH)]}"
        }

        /** Batang pemakaian: alur abu-abu dengan isi berwarna. */
        private fun renderBar(ctx: Context, frac: Double, color: Int): Bitmap {
            val dp = ctx.resources.displayMetrics.density
            val w = (240 * dp).toInt().coerceIn(240, 800)
            val h = (5 * dp).toInt().coerceAtLeast(6)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val r = h / 2f
            paint.color = 0xFF5E5E5E.toInt()
            c.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, paint)
            if (frac > 0) {
                paint.color = color
                val fw = (w * frac).toFloat().coerceAtLeast(h.toFloat())
                c.drawRoundRect(RectF(0f, 0f, fw, h.toFloat()), r, r, paint)
            }
            return bmp
        }

        private fun canvas(ctx: Context): Pair<Bitmap, Float> {
            val dp = ctx.resources.displayMetrics.density
            val size = (120 * dp).toInt().coerceIn(180, 400)
            return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888) to size / 300f
        }

        /** Gambar tombol bergaya coretan sesuai keadaan room. */
        private fun render(ctx: Context, s: PttState, letter: String, letterColor: Int, paused: Boolean): Bitmap {
            val (bmp, k) = canvas(ctx)
            val size = bmp.width
            val c = Canvas(bmp)
            val wait = s.waiting && !s.meTalking
            val outerColor = when {
                paused -> 0xFF5A5A5A.toInt()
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
            SketchDrawable("circle", outerColor, innerFill, 5f * k, if (letter == "A") 46 else 58).apply {
                setBounds((8 * k).toInt(), (8 * k).toInt(), size - (8 * k).toInt(), size - (8 * k).toInt()); draw(c)
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
                strokeWidth = 7f * k
            }
            if (paused) {
                // Dua garis jeda kuning
                paint.color = 0xFFFFD60A.toInt(); paint.strokeWidth = 14f * k
                c.drawLine(size * 0.42f, size * 0.30f, size * 0.42f, size * 0.52f, paint)
                c.drawLine(size * 0.58f, size * 0.30f, size * 0.58f, size * 0.52f, paint)
            } else {
                paint.color = if (s.meTalking) 0xFFFFD60A.toInt() else 0xFFFF453A.toInt()
                val ms = size * 0.26f
                val mic = Sketch.path("mic", ms, ms, 7f * k, 48)
                mic.offset((size - ms) / 2f, size * 0.17f)
                c.drawPath(mic, paint)
            }
            val word = when {
                paused -> "JEDA"
                !s.connected -> "OFF"
                s.meTalking -> "BICARA"
                wait -> "TUNGGU"
                s.talker != null -> "DENGAR"
                else -> letter
            }
            val ts = size * (if (word.length > 4) 0.13f else if (word.length > 1) 0.16f else 0.22f)
            val single = if (word == letter) letterColor else null
            Doodle.draw(c, word, (size - Doodle.width(word, ts)) / 2f, size * 0.56f, ts, 1, single, Paint(Paint.ANTI_ALIAS_FLAG))
            return bmp
        }

        /** Lingkaran abu-abu dengan tanda + untuk memilih room kedua. */
        private fun renderAdd(ctx: Context): Bitmap {
            val (bmp, k) = canvas(ctx)
            val size = bmp.width
            val c = Canvas(bmp)
            SketchDrawable("circle", 0xFF4A4A4A.toInt(), 0xFF141414.toInt(), 4f * k, 61).apply {
                setBounds((8 * k).toInt(), (8 * k).toInt(), size - (8 * k).toInt(), size - (8 * k).toInt()); draw(c)
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = 10f * k; color = 0xFF8F8F8F.toInt()
            }
            c.drawLine(size * 0.5f, size * 0.36f, size * 0.5f, size * 0.64f, paint)
            c.drawLine(size * 0.36f, size * 0.5f, size * 0.64f, size * 0.5f, paint)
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
        val slotB = intent.getBooleanExtra(EXTRA_SLOT_B, false)
        val a = PttService.state.value
        val b = PttService.second.value
        handler.removeCallbacks(autoStop)
        if (a.meTalking || a.waiting || b.meTalking || b.waiting) {
            // Ketukan kedua (di tombol mana pun) = selesai bicara
            PttService.releaseTalk()
        } else {
            // pressTalk sendiri berbunyi "tolak" bila belum tersambung atau orang lain sedang bicara
            if (slotB) PttService.pressTalkSecond() else PttService.pressTalk()
            handler.postDelayed(autoStop, MAX_TALK_MS)
        }
        refresh(ctx)
    }
}
