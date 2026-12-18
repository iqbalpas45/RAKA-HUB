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
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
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
            for (id in ids) {
                val o = try { mgr.getAppWidgetOptions(id) } catch (e: Exception) { null }
                val wDp = o?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)?.takeIf { it > 0 } ?: 300
                val hDp = o?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)?.takeIf { it > 0 } ?: 200
                try { mgr.updateAppWidget(id, build(ctx, wDp, hDp)) } catch (e: Exception) { }
            }
        }

        private fun isPaused(ctx: Context, a: PttState) =
            !a.running && PttPrefs.get(ctx).getBoolean(PttPrefs.KEY_PAUSED, false)

        private fun build(ctx: Context, wDp: Int, hDp: Int): RemoteViews {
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

            rv.setInt(R.id.widget_root, "setBackgroundResource", if (paused) R.drawable.widget_bg_paused else R.drawable.widget_bg)
            rv.setImageViewBitmap(R.id.widget_header, renderHeader(ctx, wDp))

            // Siapa yang bicara / terakhir mengirim lokasi
            val others = if (PttPrefs.MAP_ON) b.locs + a.locs else emptyMap()
            val talker = a.talker ?: b.talker
            val who = talker ?: others.maxByOrNull { it.value.ts }?.key
            val whoLoc = who?.let { others[it] }
            val me = if (PttPrefs.MAP_ON) PttGeo.me.value else null

            val (label, labelColor) = when {
                paused -> "⏸ DIJEDA · ketuk ▶ untuk lanjut" to 0xFFFFD23F.toInt()
                a.meTalking -> "ANDA BICARA · $nameA · ketuk = selesai" to 0xFFFF3D8B.toInt()
                b.meTalking -> "ANDA BICARA · $nameB · ketuk = selesai" to 0xFFFF3D8B.toInt()
                a.talker != null -> "SEDANG BICARA · $nameA" to 0xFF3EF0E8.toInt()
                b.talker != null -> "SEDANG BICARA · $nameB" to 0xFF3EF0E8.toInt()
                a.running && !a.connected -> "MENYAMBUNG…" to 0xFFBFF5F2.toInt()
                !a.running -> "OFFLINE · ketuk ▶ untuk sambung" to 0xFF9A8DB5.toInt()
                PttPrefs.hands(p) == PttPrefs.HANDS_VOX -> "🎙 BEBAS TANGAN · $nameA · bicara saja" to 0xFFFFD23F.toInt()
                PttPrefs.hands(p) == PttPrefs.HANDS_REPLY -> "🎙 BALAS OTOMATIS · $nameA" to 0xFFFFD23F.toInt()
                whoLoc != null -> "POSISI TERAKHIR" to 0xFF3EF0E8.toInt()
                else -> "SIAP · ketuk A / B = bicara" to 0xFF3EF0E8.toInt()
            }
            rv.setTextViewText(R.id.widget_label, label)
            rv.setTextColor(R.id.widget_label, labelColor)
            val big = when {
                a.meTalking || b.meTalking -> "ANDA"
                who != null -> who.uppercase()
                else -> nameA.uppercase()
            }
            rv.setTextViewText(R.id.widget_talker, big)
            rv.setTextViewText(R.id.widget_dist, when {
                whoLoc != null -> PttGeo.describe(me, whoLoc)
                talker != null && PttPrefs.MAP_ON -> "lokasi tidak dibagikan"
                else -> ""
            })

            // Nama wilayah (di luar peta): pembicara / lokasi terakhir, atau posisi sendiri
            val placeLoc = whoLoc ?: me
            val place = placeLoc?.let { PttGeo.place(ctx, it) { refresh(ctx) } }
            if (place != null) {
                rv.setTextViewText(R.id.widget_place, (if (whoLoc == null) "📍 Anda: " else "📍 ") + place)
                rv.setViewVisibility(R.id.widget_place, View.VISIBLE)
            } else rv.setViewVisibility(R.id.widget_place, View.GONE)

            // Ukuran: peta bundar sebesar tinggi isi, tombol mengisi sisa ruang
            val usageOn = PttPrefs.usage(p)?.let { it.limit > 0 && System.currentTimeMillis() < it.reset } == true
            val bodyH = hDp - 34 - (if (usageOn) 26 else 0) - 12
            val mapDp = minOf(bodyH, (wDp * 0.45f).toInt()).coerceAtLeast(0)
            val showMap = PttPrefs.MAP_ON && mapDp >= 80
            val rightW = wDp - 16 - (if (showMap) mapDp + 8 else 0)
            val cellW = ((rightW - 8) / 2).coerceAtLeast(60)
            val btnH = (bodyH - 84 - 4 - 16).coerceIn(36, 200)
            if (showMap && Build.VERSION.SDK_INT >= 31) {
                rv.setViewLayoutWidth(R.id.widget_map, mapDp.toFloat(), TypedValue.COMPLEX_UNIT_DIP)
                rv.setViewLayoutHeight(R.id.widget_map, mapDp.toFloat(), TypedValue.COMPLEX_UNIT_DIP)
            }

            // Minimap (disembunyikan bila widget terlalu kecil)
            if (!showMap) {
                rv.setViewVisibility(R.id.widget_map, View.GONE)
            } else {
                val map = MiniMap.load(ctx)
                if (map == null) {
                    MiniMap.update(ctx, MiniMap.Snapshot(me, others, who)) { refresh(ctx) }
                    rv.setViewVisibility(R.id.widget_map, View.GONE)
                } else {
                    rv.setImageViewBitmap(R.id.widget_map, map)
                    rv.setViewVisibility(R.id.widget_map, View.VISIBLE)
                    rv.setOnClickPendingIntent(R.id.widget_map,
                        if (who != null && whoLoc != null) PendingIntent.getActivity(ctx, 48, PttGeo.mapIntent(who, whoLoc), flags)
                        else openMain)
                }
            }

            // Tombol A (room utama)
            rv.setImageViewBitmap(R.id.widget_img, renderButton(ctx, a, "A", paused, cellW, btnH))
            rv.setTextViewText(R.id.widget_name_a, "$nameA · ${sub(a, paused)}")
            rv.setViewVisibility(R.id.widget_sub_a, View.GONE)
            rv.setOnClickPendingIntent(R.id.widget_cell_a,
                if (a.connected) PendingIntent.getBroadcast(ctx, 42,
                    Intent(ctx, PttWidget::class.java).setAction(ACTION_TAP), flags)
                else openMain)

            // Tombol B (room kedua) atau ajakan memilihnya
            if (nameB == null) {
                rv.setImageViewBitmap(R.id.widget_img_b, renderButton(ctx, null, "+", paused, cellW, btnH))
                rv.setTextViewText(R.id.widget_name_b, "Room B · ketuk untuk pilih")
                rv.setOnClickPendingIntent(R.id.widget_cell_b, PendingIntent.getActivity(ctx, 47,
                    Intent(ctx, MainActivity::class.java).putExtra(EXTRA_PICK_SECOND, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags))
            } else {
                rv.setImageViewBitmap(R.id.widget_img_b, renderButton(ctx, b, "B", paused, cellW, btnH))
                rv.setTextViewText(R.id.widget_name_b, "$nameB · ${sub(b, paused)}")
                rv.setOnClickPendingIntent(R.id.widget_cell_b,
                    if (b.connected) PendingIntent.getBroadcast(ctx, 46,
                        Intent(ctx, PttWidget::class.java).setAction(ACTION_TAP).putExtra(EXTRA_SLOT_B, true), flags)
                    else openMain)
            }
            rv.setViewVisibility(R.id.widget_sub_b, View.GONE)
            rv.setViewVisibility(R.id.widget_cell_b, View.VISIBLE)

            // Pemakaian bandwidth server (Render) bulan ini
            val u = PttPrefs.usage(p)?.takeIf { it.limit > 0 && System.currentTimeMillis() < it.reset }
            if (u == null) {
                rv.setViewVisibility(R.id.widget_usage, View.GONE)
            } else {
                val frac = (u.used.toDouble() / u.limit).coerceIn(0.0, 1.0)
                val (bar, text) = when {
                    frac >= 0.9 -> 0xFFE24B4A.toInt() to 0xFFF09595.toInt()
                    frac >= 0.7 -> 0xFFFF7A3D.toInt() to 0xFFFFC93C.toInt()
                    else -> 0xFF3EF0E8.toInt() to 0xFFBFF5F2.toInt()
                }
                rv.setTextViewText(R.id.widget_usage_text, usageText(u))
                rv.setTextColor(R.id.widget_usage_text, text)
                rv.setImageViewBitmap(R.id.widget_usage_bar, renderBar(ctx, frac, bar))
                rv.setViewVisibility(R.id.widget_usage, View.VISIBLE)
            }

            // Ikon jeda / lanjut: keduanya langsung dari widget
            if (a.running) {
                rv.setTextViewText(R.id.widget_pause, "⏸")
                rv.setTextColor(R.id.widget_pause, 0xFF3EF0E8.toInt())
                rv.setInt(R.id.widget_pause, "setBackgroundResource", R.drawable.widget_btn)
                rv.setOnClickPendingIntent(R.id.widget_pause,
                    PendingIntent.getBroadcast(ctx, 44, Intent(ctx, PttWidget::class.java).setAction(ACTION_PAUSE), flags))
            } else {
                rv.setTextViewText(R.id.widget_pause, "▶")
                rv.setTextColor(R.id.widget_pause, if (paused) 0xFF120A22.toInt() else 0xFF3EF0E8.toInt())
                rv.setInt(R.id.widget_pause, "setBackgroundResource", if (paused) R.drawable.widget_btn_paused else R.drawable.widget_btn)
                rv.setOnClickPendingIntent(R.id.widget_pause, PendingIntent.getActivity(ctx, 45,
                    Intent(ctx, WidgetActionActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION), flags))
            }
            return rv
        }

        /** Langit senja bergaris + judul RAKA PTT. */
        private fun renderHeader(ctx: Context, wDp: Int): Bitmap {
            val dp = ctx.resources.displayMetrics.density
            val w = (wDp * dp).toInt().coerceIn(300, 1400)
            val h = (34 * dp).toInt().coerceAtLeast(48)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val k = h / 62f
            p.color = 0xFF2B0F3F.toInt(); c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
            p.color = 0xFFFFC93C.toInt(); c.drawRect(0f, h - 42 * k, w.toFloat(), h - 34 * k, p)
            p.color = 0xFFFF7A3D.toInt(); c.drawRect(0f, h - 34 * k, w.toFloat(), h - 22 * k, p)
            p.color = 0xFFFF3D8B.toInt(); c.drawRect(0f, h - 22 * k, w.toFloat(), h.toFloat(), p)
            val sunR = 58 * k
            p.color = 0xE6FFE08A.toInt()
            c.drawArc(RectF(w / 2f - sunR, h - sunR, w / 2f + sunR, h + sunR), 180f, 180f, true, p)
            p.color = 0xFF120A22.toInt()
            c.drawRect(0f, h - 3 * k, w.toFloat(), h.toFloat(), p)
            c.drawRect(0f, h - 11 * k, w.toFloat(), h - 8 * k, p)
            c.drawRect(0f, h - 17 * k, w.toFloat(), h - 15 * k, p)
            p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC)
            p.textSize = 24 * k
            p.setShadowLayer(4 * k, 0f, 2 * k, 0xAA120A22.toInt())
            val x = 14 * k
            val y = 29 * k
            p.color = 0xFFFFFFFF.toInt(); c.drawText("RAKA", x, y, p)
            p.color = 0xFF3EF0E8.toInt(); c.drawText(" PTT", x + p.measureText("RAKA"), y, p)
            return bmp
        }

        /** Tombol room berbentuk kotak miring neon; warna menurut keadaan room. */
        private fun renderButton(ctx: Context, s: PttState?, letter: String, paused: Boolean, wDp: Int, hDp: Int): Bitmap {
            val dp = ctx.resources.displayMetrics.density
            // Bentuk mengikuti ruang tombol (tidak lebih tinggi dari lebarnya), maks ±600 px
            val scale = minOf(dp, 600f / maxOf(wDp, hDp))
            val w = (wDp * scale).toInt().coerceAtLeast(80)
            val h = (minOf(hDp, wDp) * scale).toInt().coerceAtLeast(40)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val skew = h * 0.22f
            val sw = minOf(h, w) * 0.06f
            val shape = Path().apply {
                moveTo(skew + sw, sw); lineTo(w - sw, sw); lineTo(w - skew - sw, h - sw); lineTo(sw, h - sw); close()
            }
            val wait = s != null && s.waiting && !s.meTalking
            // (isi, garis, huruf); isi 0 = hanya garis
            val (fill, line, ink) = when {
                s == null -> Triple(0, 0xFF5E4A7A.toInt(), 0xFF9A8DB5.toInt())
                paused -> Triple(0xFFFFD23F.toInt(), 0xFFFFD23F.toInt(), 0xFF120A22.toInt())
                !s.connected -> Triple(0, 0xFF5E4A7A.toInt(), 0xFF9A8DB5.toInt())
                s.meTalking -> Triple(0xFFFF3D8B.toInt(), 0xFFFF3D8B.toInt(), 0xFF120A22.toInt())
                wait -> Triple(0xFFFF7A3D.toInt(), 0xFFFF7A3D.toInt(), 0xFF120A22.toInt())
                s.talker != null -> Triple(0xFF2B0F3F.toInt(), 0xFFFF3D8B.toInt(), 0xFFFF3D8B.toInt())
                else -> Triple(0, 0xFF3EF0E8.toInt(), 0xFF3EF0E8.toInt())
            }
            if (fill != 0) { p.style = Paint.Style.FILL; p.color = fill; c.drawPath(shape, p) }
            p.style = Paint.Style.STROKE; p.strokeWidth = sw; p.strokeJoin = Paint.Join.ROUND; p.color = line
            c.drawPath(shape, p)
            p.style = Paint.Style.FILL; p.color = ink
            p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC)
            p.textSize = minOf(h * 0.6f, w * 0.4f); p.textAlign = Paint.Align.CENTER
            val word = when {
                s == null -> letter
                paused -> "II"
                s.meTalking -> "ON AIR"
                wait -> "TUNGGU"
                else -> letter
            }
            if (word.length > 2) p.textSize = minOf(h * 0.34f, w * 0.17f)
            val fm = p.fontMetrics
            c.drawText(word, w / 2f, h / 2f - (fm.ascent + fm.descent) / 2f, p)
            return bmp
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

    }

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        refresh(ctx)
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, newOptions: android.os.Bundle) {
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
