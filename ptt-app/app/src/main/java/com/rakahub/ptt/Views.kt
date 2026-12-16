package com.rakahub.ptt

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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
        set(v) { field = v; invalidate() }
    var listening = false
        set(v) { field = v; invalidate() }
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

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (doodle) {
            val on = talking
            outer!!.color = if (on) 0xFFFF9F1C.toInt() else if (listening) 0xFF1EA7FF.toInt() else 0xFF4A4A4A.toInt()
            inner!!.color = if (on) 0xFFFFD60A.toInt() else 0xFF2A2A2A.toInt()
            outer.draw(canvas); inner.draw(canvas)
            micColor = if (on) 0xFFFF9F1C.toInt() else 0xFFFF453A.toInt()
            strokeMic(canvas)
            val word = when { on -> "BICARA"; listening -> "DENGAR"; else -> "TAHAN" }
            val size = w * 0.15f
            Doodle.draw(canvas, word, (w - Doodle.width(word, size)) / 2f, h * 0.5f, size, if (on) 0 else 3, null, paint)
        } else {
            val on = talking
            ring1!!.color = if (on) 0xFFFF4D1F.toInt() else if (listening) 0xFF2E6BE6.toInt() else 0xFF4A4644.toInt()
            ring2!!.color = if (on) 0xFFFF8A5C.toInt() else 0xFF6B6562.toInt()
            ring1.draw(canvas); ring2.draw(canvas)
            paint.style = Paint.Style.FILL
            paint.color = if (listening && !on) 0xFF2E6BE6.toInt() else 0xFFFF4D1F.toInt()
            if (on) paint.setShadowLayer(28 * dp, 0f, 0f, 0x99FF4D1F.toInt()) else paint.clearShadowLayer()
            canvas.drawCircle(w / 2f, h / 2f, w * 0.2f, paint)
            paint.clearShadowLayer()
            micColor = 0xFF1B1B1B.toInt()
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
