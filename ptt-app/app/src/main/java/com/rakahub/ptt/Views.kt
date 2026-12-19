package com.rakahub.ptt

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlin.math.min

/** Teks huruf doodle (skin Doodle). */
class DoodleTextView(ctx: Context) : View(ctx) {
    var text: String = ""
        set(v) { field = v; requestLayout(); invalidate() }
    var sizePx: Float = 40f
        set(v) { field = v; requestLayout(); invalidate() }
    var offset: Int = 0
        set(v) { field = v; invalidate() }
    var single: Int? = null
        set(v) { field = v; invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = Doodle.width(text, sizePx) + sizePx * 0.4f
        setMeasuredDimension(
            resolveSize(w.toInt(), widthMeasureSpec),
            resolveSize(Doodle.height(sizePx).toInt() + (sizePx * 0.3f).toInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = Doodle.width(text, sizePx)
        Doodle.draw(canvas, text, (width - w) / 2f, sizePx * 0.15f, sizePx, offset, single, paint)
    }

    init { contentDescription = "" }
}

/** Kode QR undangan: titik-titik (Dot Matrix) atau kotak putih (Doodle). */
class QrView(ctx: Context) : View(ctx) {
    var content: String = ""
        set(v) { field = v; build(); invalidate() }
    var dots = true
    var onColor = Color.WHITE
    var accent = Color.WHITE
    var offColor = Color.TRANSPARENT
    private var cells: Array<BooleanArray> = emptyArray()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun build() {
        cells = try {
            val m = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))
            Array(m.height) { y -> BooleanArray(m.width) { x -> m.get(x, y) } }
        } catch (e: Exception) { emptyArray() }
    }

    override fun onDraw(canvas: Canvas) {
        if (cells.isEmpty()) return
        val n = cells.size
        val cell = min(width, height).toFloat() / n
        val ox = (width - cell * n) / 2f; val oy = (height - cell * n) / 2f
        for (y in 0 until n) for (x in 0 until n) {
            val on = cells[y][x]
            val finderCore = (x in 2..4 || x in n - 5..n - 3) && (y in 2..4 || y in n - 5..n - 3) && !(x >= n - 5 && y >= n - 5)
            paint.color = when { on && finderCore -> accent; on -> onColor; else -> offColor }
            if (paint.color == Color.TRANSPARENT) continue
            val cx = ox + x * cell + cell / 2f; val cy = oy + y * cell + cell / 2f
            if (dots) canvas.drawCircle(cx, cy, cell * 0.38f, paint)
            else canvas.drawRect(cx - cell / 2f, cy - cell / 2f, cx + cell / 2f, cy + cell / 2f, paint)
        }
    }
}

/** Tombol bicara besar. Digambar sendiri sesuai skin; tahan untuk bicara. */
class TalkButtonView(ctx: Context, private val doodle: Boolean, private val dp: Float) : View(ctx) {
    var talking = false
        set(v) {
            if (v && !field) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)
            field = v; invalidate()
        }
    var listening = false
        set(v) { field = v; invalidate() }

    /** Sedang memakai room B: warna siap jadi cyan supaya beda jelas dengan room A (pink). */
    var slotB = false
        set(v) { if (field != v) { field = v; invalidate() } }

    /** Room dijeda: tombol abu-abu dengan tanda jeda kuning dan tulisan JEDA. */
    var paused = false
        set(v) { if (field != v) { field = v; invalidate() } }

    private fun drawPaused(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (doodle) {
            outer!!.color = 0xFF3A3A3A.toInt(); inner!!.color = 0xFF2A2A2A.toInt()
            outer.draw(canvas); inner.draw(canvas)
        } else {
            ring1!!.color = 0xFF4A3A5A.toInt(); ring2!!.color = 0xFF4A3A5A.toInt()
            ring1.draw(canvas); ring2.draw(canvas)
        }
        val yellow = 0xFFFFD60A.toInt()
        paint.style = Paint.Style.FILL
        paint.color = yellow
        val bw = w * 0.065f; val bh = h * 0.24f
        val cy = if (doodle) h * 0.37f else h / 2f
        canvas.drawRoundRect(w / 2f - bw * 1.7f, cy - bh / 2f, w / 2f - bw * 0.7f, cy + bh / 2f, bw / 2f, bw / 2f, paint)
        canvas.drawRoundRect(w / 2f + bw * 0.7f, cy - bh / 2f, w / 2f + bw * 1.7f, cy + bh / 2f, bw / 2f, bw / 2f, paint)
        if (doodle) {
            val size = w * 0.15f
            Doodle.draw(canvas, "JEDA", (w - Doodle.width("JEDA", size)) / 2f, h * 0.56f, size, 0, yellow, paint)
        }
        paint.style = Paint.Style.FILL
    }

    /** Jari sedang menekan tombol: tombol mengecil, bergetar, dan berubah warna sebelum giliran bicara didapat. */
    var held = false
        set(v) {
            if (field == v) return
            field = v
            val s = if (v) 0.9f else 1f
            animate().scaleX(s).scaleY(s).setDuration(if (v) 80L else 180L).start()
            if (v) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)
            invalidate()
        }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outer = if (doodle) SketchDrawable("circle", 0xFF4A4A4A.toInt(), null, 1.6f * dp, 46) else null
    private val inner = if (doodle) SketchDrawable("circle", 0xFF2A2A2A.toInt(), null, 1.4f * dp, 47) else null
    private val ring1 = if (!doodle) DotRingDrawable(0xFF4A4644.toInt(), 4f * dp, 9f * dp) else null
    private val ring2 = if (!doodle) DotRingDrawable(0xFF6B6562.toInt(), 4f * dp, 9f * dp) else null
    private var micPath = Path()
    private var micColor = 0

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Tahan untuk bicara"
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val want = (300 * dp).toInt()
        val w = resolveSize(want, widthMeasureSpec)
        val h = resolveSize(want, heightMeasureSpec)
        val s = min(w, h)
        setMeasuredDimension(s, s)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val inset = (14 * dp).toInt()
        outer?.setBounds(0, 0, w, h); inner?.setBounds(inset, inset, w - inset, h - inset)
        ring1?.setBounds(0, 0, w, h)
        val r2 = (w * 0.13f).toInt(); ring2?.setBounds(r2, r2, w - r2, h - r2)
        val ms = (if (doodle) 0.2f else 0.15f) * w
        micPath = Sketch.path("mic", ms, ms, 2.4f * dp, 48)
        micPath.offset((w - ms) / 2f, if (doodle) h * 0.22f else (h - ms) / 2f)
    }

    /** Gelombang yang memancar keluar saat bicara (oranye) atau mendengar (biru). */
    private fun drawWaves(canvas: Canvas, color: Int, periodMs: Long) {
        val w = width.toFloat(); val h = height.toFloat()
        val t = (SystemClock.uptimeMillis() % periodMs).toFloat() / periodMs
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f * dp
        for (k in 0 until 2) {
            val f = (t + k * 0.5f) % 1f
            paint.color = color
            paint.alpha = ((1f - f) * 200).toInt()
            canvas.drawCircle(w / 2f, h / 2f, w * (0.3f + 0.2f * f) - 2f * dp, paint)
        }
        paint.alpha = 255
        paint.style = Paint.Style.FILL
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        if (paused) { drawPaused(canvas); return }
        val w = width.toFloat(); val h = height.toFloat()
        val wait = held && !talking
        if (talking) drawWaves(canvas, if (doodle) 0xFFFF9F1C.toInt() else 0xFFFF8A3D.toInt(), 900L)
        else if (listening) drawWaves(canvas, if (doodle) 0xFF1EA7FF.toInt() else 0xFF3EF0E8.toInt(), 1600L)
        if (doodle) {
            val on = talking
            outer!!.color = when { on -> 0xFFFF9F1C.toInt(); wait -> 0xFFFFD60A.toInt(); listening -> 0xFF1EA7FF.toInt(); else -> 0xFF4A4A4A.toInt() }
            inner!!.color = when { on -> 0xFFFFD60A.toInt(); wait -> 0xFF2ECC71.toInt(); else -> 0xFF2A2A2A.toInt() }
            outer.draw(canvas); inner.draw(canvas)
            micColor = when { on -> 0xFFFF9F1C.toInt(); wait -> 0xFFFFD60A.toInt(); else -> 0xFFFF453A.toInt() }
            strokeMic(canvas)
            val word = when { on -> "BICARA"; wait -> "TUNGGU"; listening -> "DENGAR"; else -> "TAHAN" }
            val size = w * 0.15f
            Doodle.draw(canvas, word, (w - Doodle.width(word, size)) / 2f, h * 0.5f, size, if (on || wait) 0 else 3, null, paint)
        } else {
            val on = talking
            // Tema neon tropis: pink (siap), oranye senja (bicara), kuning (tunggu), cyan (mendengar)
            ring1!!.color = when { on -> 0xFFFF8A3D.toInt(); wait -> 0xFFFFD23F.toInt(); listening -> 0xFF3EF0E8.toInt(); slotB -> 0xFF3EF0E8.toInt(); else -> 0xFFFF3D8B.toInt() }
            ring2!!.color = when { on -> 0xFFFFD23F.toInt(); wait -> 0xFFFFE9A0.toInt(); listening -> 0xFF9FF8F4.toInt(); slotB -> 0xFF2A7F9E.toInt(); else -> 0xFF8A4FC0.toInt() }
            ring1.draw(canvas); ring2.draw(canvas)
            paint.style = Paint.Style.FILL
            paint.color = when { on -> 0xFFFF8A3D.toInt(); wait -> 0xFFFFD23F.toInt(); listening -> 0xFF3EF0E8.toInt(); slotB -> 0xFF3EF0E8.toInt(); else -> 0xFFFF3D8B.toInt() }
            paint.setShadowLayer((if (on) 30 else 18) * dp, 0f, 0f, (paint.color and 0x00FFFFFF) or (if (on) 0xCC000000 else 0x88000000).toInt())
            canvas.drawCircle(w / 2f, h / 2f, w * 0.2f, paint)
            paint.clearShadowLayer()
            micColor = 0xFF1A0A2E.toInt()
            strokeMic(canvas)
        }
    }

    private fun strokeMic(canvas: Canvas) {
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = 2.6f * dp
        paint.color = micColor
        canvas.drawPath(micPath, paint)
        paint.style = Paint.Style.FILL
    }

    init { setLayerType(LAYER_TYPE_SOFTWARE, null) }
}
