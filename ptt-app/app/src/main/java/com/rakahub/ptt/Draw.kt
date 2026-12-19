package com.rakahub.ptt

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/** Pembangkit acak kecil yang hasilnya selalu sama untuk seed yang sama (coretan tidak berubah tiap digambar ulang). */
class Rng(seed: Int) {
    private var s = ((seed.toLong() % 233280L) + 233280L) % 233280L
    fun next(): Float {
        s = (s * 9301L + 49297L) % 233280L
        return s / 233280f
    }
    fun j(a: Float) = (next() - 0.5f) * a
}

private fun parseStrokes(d: String): List<List<FloatArray>> =
    d.split('M').filter { it.isNotBlank() }.map { stroke ->
        stroke.split('L').map { p -> p.split(',').let { floatArrayOf(it[0].toFloat(), it[1].toFloat()) } }
    }

/** Garis patah yang digoyang: tiap ruas dipecah jadi beberapa titik lalu digeser acak. */
private fun wobble(strokes: List<List<FloatArray>>, rng: Rng, amt: Float, step: Float, overshoot: Boolean): List<List<FloatArray>> =
    strokes.map { pts ->
        val out = ArrayList<FloatArray>()
        pts.forEachIndexed { i, pt ->
            if (i > 0) {
                val a = pts[i - 1]
                val n = max(1, (hypot(pt[0] - a[0], pt[1] - a[1]) / step).roundToInt())
                for (t in 1 until n) {
                    out += floatArrayOf(
                        a[0] + (pt[0] - a[0]) * t / n + rng.j(amt * 0.7f),
                        a[1] + (pt[1] - a[1]) * t / n + rng.j(amt * 0.7f)
                    )
                }
            }
            out += floatArrayOf(pt[0] + rng.j(amt), pt[1] + rng.j(amt))
        }
        if (overshoot && out.size > 1 && rng.next() > 0.5f) {
            val l = out[out.size - 1]; val p = out[out.size - 2]
            out += floatArrayOf(l[0] + (l[0] - p[0]) * 0.25f + rng.j(0.6f), l[1] + (l[1] - p[1]) * 0.25f + rng.j(0.6f))
        }
        out
    }

private fun toPath(strokes: List<List<FloatArray>>, sx: Float, sy: Float, s: Float, path: Path = Path()): Path {
    for (pts in strokes) {
        pts.forEachIndexed { i, p ->
            val x = sx + p[0] * s; val y = sy + p[1] * s
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
    }
    return path
}

/** Huruf doodle warna-warni ala jam Garmin, digambar sebagai garis patah yang berantakan. */
object Doodle {
    val PALETTE = intArrayOf(
        0xFFFF9F1C.toInt(), 0xFF2ECC71.toInt(), 0xFFFF5FA2.toInt(), 0xFF1EA7FF.toInt(),
        0xFFB15CFF.toInt(), 0xFFFFD60A.toInt(), 0xFFFF453A.toInt()
    )
    private const val O = "M2,0.2L4,0L5.5,1.4L6,5L5.4,8.6L3.6,10L1.8,9.8L0.4,8.4L0,5L0.6,1.6L2,0.2"
    private const val P = "M0.6,10L0.6,0L3.8,0.2L5.4,1.6L5.4,3.8L3.8,5.2L0.6,5.2"
    private val G = mapOf(
        '0' to O, 'O' to O, 'Q' to O + "M3.6,7.4L5.8,10.2",
        '1' to "M1,2.6L3.6,0L3.4,10",
        '2' to "M0.6,3L1.4,1L3.2,0.2L5,0.8L5.6,2.8L5,5L3,7.4L0.6,9.8L5.8,9.6",
        '3' to "M0.5,1.5L2.8,0.2L5,0.9L5.5,2.8L4.4,4.2L2.2,4.9L4.6,5.6L5.8,7.6L5,9.4L2.8,10L0.6,9",
        '4' to "M2.4,0L0.4,6.8L5.8,6.7M4.6,1L4.8,10",
        '5' to "M5.6,0.3L1.2,0.4L0.8,4.4L2.8,3.8L5,4.8L5.6,7.2L4.6,9.4L2.6,10L0.6,8.8",
        '6' to "M5,0.5L3.4,0L1.4,2L0.4,6L0.8,8.6L2.8,10L4.8,9.4L5.6,7.2L5,5.4L3.6,4.8L1.6,5.4L0.6,6.6",
        '7' to "M0.4,0.6L5.8,0.4L2.4,10",
        '8' to "M3,4.6L1.2,3.6L0.8,1.6L2.2,0.2L4,0.2L5.2,1.6L4.8,3.6L3,4.6L0.8,5.8L0.2,8L1.6,9.8L4.4,9.8L5.8,8L5.2,5.8L3,4.6",
        '9' to "M5.4,2.6L4.2,0.4L2.2,0.2L0.6,1.6L0.4,3.6L1.8,5.4L3.8,5.2L5.4,3.4L5,10",
        'A' to "M0.3,10L2.8,0L3.4,0L5.8,10M1.2,6.4L4.8,6.4",
        'B' to "M0.6,0L0.6,10L4,9.8L5.6,8.4L5.4,6.2L3.6,5L0.6,5M0.6,0L3.6,0.2L5,1.4L4.8,3.8L3.6,5",
        'C' to "M5.6,1.6L4,0.2L2,0.2L0.6,2L0.2,5L0.6,8L2,9.8L4,9.8L5.6,8.4",
        'D' to "M0.6,0L0.6,10L3.2,9.8L5.2,8L5.8,5L5.2,2L3.2,0.2L0.6,0",
        'E' to "M5.6,0.2L0.6,0L0.6,10L5.6,9.8M0.6,5L4.4,5",
        'F' to "M5.6,0.2L0.6,0L0.6,10M0.6,5L4.4,5",
        'G' to "M5.6,1.6L4,0.2L2,0.2L0.6,2L0.2,5L0.6,8L2,9.8L4.2,9.8L5.6,8.2L5.6,5.4L3.4,5.4",
        'H' to "M0.6,0L0.6,10M5.4,0L5.4,10M0.6,5L5.4,5",
        'I' to "M3,0L3,10M1.4,0L4.6,0M1.4,10L4.6,10",
        'J' to "M5,0L5,7.6L3.8,9.8L1.8,9.8L0.6,8",
        'K' to "M0.6,0L0.6,10M5.4,0L0.8,5.6M2.2,4L5.8,10",
        'L' to "M0.8,0L0.6,10L5.4,9.8",
        'M' to "M0.4,10L0.8,0L3,6L5.2,0L5.6,10",
        'N' to "M0.6,10L0.6,0L5.4,10L5.4,0",
        'P' to P, 'R' to P + "M2.6,5.2L5.6,10",
        'S' to "M5.4,1.4L3.8,0.2L1.8,0.2L0.6,1.6L0.8,3.6L3,4.8L5.2,6.2L5.6,8.2L4.4,9.8L2.2,10L0.4,8.8",
        'T' to "M0.2,0.4L5.8,0.2M3,0.3L3.2,10",
        'U' to "M0.6,0L0.4,7.6L1.8,9.8L4.2,9.8L5.6,7.6L5.6,0",
        'V' to "M0.2,0L3,10L5.8,0",
        'W' to "M0.2,0L1.4,10L3,4.2L4.6,10L5.8,0",
        'X' to "M0.4,0L5.6,10M5.6,0L0.4,10",
        'Y' to "M0.4,0L3,5L5.6,0M3,5L3,10",
        'Z' to "M0.4,0.4L5.6,0.2L0.4,9.8L5.8,9.6",
        '-' to "M1,5.2L5,5",
        ':' to "M3,2.6L3.05,2.7M3,7.4L3.05,7.5",
        '.' to "M3,9.4L3.05,9.5",
        '!' to "M3,0L3,6.6M3,9.4L3.05,9.5",
        '?' to "M0.8,2L2,0.2L4.2,0.2L5.4,1.8L5,3.8L3,5.4L3,7M3,9.4L3.05,9.5"
    )
    private val parsed = HashMap<Char, List<List<FloatArray>>>()

    private fun glyph(ch: Char) = G[ch]?.let { d -> parsed.getOrPut(ch) { parseStrokes(d) } }
    private fun narrow(ch: Char) = ch == ':' || ch == '.' || ch == '!' || ch == '1' || ch == 'I'
    private fun advance(ch: Char, size: Float) = when {
        ch == ' ' -> size * 0.35f
        glyph(ch) == null -> 0f
        narrow(ch) -> size * 0.45f
        else -> size * 0.72f
    }

    fun width(text: String, size: Float): Float =
        text.uppercase().sumOf { advance(it, size).toDouble() }.toFloat() + size * 0.02f * max(0, text.length - 1)

    fun height(size: Float) = size * 1.3f

    /** Gambar [text] mulai dari kiri-atas (left, top). Tiap huruf punya warna sendiri kecuali [color] diisi. */
    fun draw(c: Canvas, text: String, left: Float, top: Float, size: Float, offset: Int = 0, color: Int? = null, paint: Paint = Paint()) {
        paint.isAntiAlias = true
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        var x = left
        var k = 0
        for (ch in text.uppercase()) {
            val w = advance(ch, size)
            val strokes = glyph(ch)
            if (strokes != null) {
                val rng = Rng(ch.code * 131 + k * 977 + offset * 53)
                val messy = wobble(strokes, rng, 1.6f, 2.2f, true)
                val h = size * 1.2f
                val s = min(w / 8f, h / 12f)
                val ox = x + (w - 8f * s) / 2f + s
                val oy = top + (h - 12f * s) / 2f + s
                val tilt = rng.j(30f)
                val lift = rng.j(size * 0.22f)
                val scale = 0.82f + rng.next() * 0.36f
                val skew = rng.j(14f)
                val cx = x + w / 2f; val cy = top + h / 2f
                c.save()
                c.translate(cx, cy + lift)
                c.rotate(tilt)
                c.skew(tan(Math.toRadians(skew.toDouble())).toFloat(), 0f)
                c.scale(scale, scale)
                c.translate(-cx, -cy)
                paint.color = color ?: PALETTE[(k + offset) % PALETTE.size]
                paint.strokeWidth = (if (size < 30f) 1.3f else 0.95f) * s
                c.drawPath(toPath(messy, ox, oy, s), paint)
                c.restore()
                k++
            }
            x += w + size * 0.02f
        }
    }
}

/** Ikon dan bentuk coretan tangan: lingkaran dan tombol yang penyok, ikon dari garis bergoyang. */
object Sketch {
    private val ICON = mapOf(
        "back" to "M15,4L7,12L15,20",
        "plus" to "M12,4L12,20M4,12L20,12",
        "check" to "M4,13L9,18L20,5",
        "mic" to "M9,3L15,3L15,14L9,14L9,3M5,10L6,16L12,19L18,16L19,10M12,19L12,22",
        "share" to "M12,3L12,15M7,8L12,3L17,8M4,13L4,21L20,21L20,13",
        "heart" to "M12,20L4,12L3,7L6,4L10,5L12,8L14,5L18,4L21,7L20,12L12,20",
        "people" to "M9,3L12,5L12,9L9,11L6,9L6,5L9,3M2,21L3,16L9,13L15,16L16,21M17,9L21,9M19,7L19,11",
        "copy" to "M8,8L20,8L20,21L8,21L8,8M4,16L4,3L16,3",
        "qr" to "M3,3L10,3L10,10L3,10L3,3M14,3L21,3L21,10L14,10L14,3M3,14L10,14L10,21L3,21L3,14M14,14L17,14M20,14L21,17M14,18L18,21",
        "exit" to "M14,4L20,4L20,20L14,20M3,12L14,12M9,7L14,12L9,17",
        "pause" to "M8,5L8,19M16,5L16,19",
        "play" to "M7,4L19,12L7,20L7,4",
        "sliders" to "M4,7L14,7M18,7L20,7M16,4L16,10M4,17L8,17M12,17L20,17M10,14L10,20",
        "swap" to "M4,8L18,8M14,4L18,8L14,12M20,16L6,16M10,12L6,16L10,20",
        "paste" to "M8,4L16,4L16,7L8,7L8,4M6,5L4,5L4,21L20,21L20,5L18,5",
        "palette" to "M12,3L18,5L21,11L19,17L13,21L8,20L9,16L5,15L3,10L6,5L12,3M8,9L8.2,9.2M13,7L13.2,7.2M16,11L16.2,11.2"
    )

    fun path(kind: String, w: Float, h: Float, strokePx: Float, seed: Int, amt: Float = 1.6f): Path {
        val rng = Rng(seed * 7919 + 11)
        val path = Path()
        when (kind) {
            "circle" -> {
                val cx = w / 2f; val cy = h / 2f
                val rx = w / 2f - strokePx * 2f; val ry = h / 2f - strokePx * 2f
                val n = 26; val start = rng.next() * 6.28f
                for (i in 0..n + 3) {
                    val a = start + i.toFloat() / n * 6.283f
                    val k = 1f + rng.j(0.05f)
                    val x = cx + cos(a) * rx * k; val y = cy + sin(a) * ry * k
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
            }
            "pill" -> {
                val r = min(h / 2f - strokePx, w / 2f - strokePx)
                val x0 = strokePx * 1.5f; val y0 = strokePx * 1.5f
                val x1 = w - strokePx * 1.5f; val y1 = h - strokePx * 1.5f
                val pts = ArrayList<FloatArray>()
                val jit = min(3f, h / 16f)
                fun seg(ax: Float, ay: Float, bx: Float, by: Float) {
                    val n = max(2, (hypot(bx - ax, by - ay) / 22f).roundToInt())
                    for (t in 0 until n) pts += floatArrayOf(ax + (bx - ax) * t / n + rng.j(jit), ay + (by - ay) * t / n + rng.j(jit))
                }
                fun arc(cx: Float, cy: Float, a0: Float) {
                    for (t in 0 until 4) {
                        val a = a0 + t / 4f * 1.571f
                        pts += floatArrayOf(cx + cos(a) * r + rng.j(jit * 0.8f), cy + sin(a) * r + rng.j(jit * 0.8f))
                    }
                }
                seg(x0 + r, y0, x1 - r, y0); arc(x1 - r, y0 + r, -1.571f)
                seg(x1, y0 + r, x1, y1 - r); arc(x1 - r, y1 - r, 0f)
                seg(x1 - r, y1, x0 + r, y1); arc(x0 + r, y1 - r, 1.571f)
                seg(x0, y1 - r, x0, y0 + r); arc(x0 + r, y0 + r, 3.142f)
                pts += floatArrayOf(pts[0][0] + 6f + rng.j(4f), pts[0][1] + rng.j(3f))
                pts.forEachIndexed { i, p -> if (i == 0) path.moveTo(p[0], p[1]) else path.lineTo(p[0], p[1]) }
            }
            else -> {
                val d = ICON[kind] ?: ICON.getValue("mic")
                val s = min(w, h) / 24f
                val strokes = parseStrokes(d)
                toPath(if (amt > 0f) wobble(strokes, rng, amt, 3.2f, false) else strokes, (w - 24f * s) / 2f, (h - 24f * s) / 2f, s, path)
            }
        }
        return path
    }
}

/** Latar/ikon coretan yang bisa dipasang sebagai background atau gambar sebuah View. */
class SketchDrawable(
    private val kind: String,
    color: Int,
    private val fill: Int? = null,
    private val strokePx: Float,
    private val seed: Int,
    private val amt: Float = 1.6f
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        strokeWidth = strokePx; this.color = color
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var path = Path()

    var color: Int
        get() = paint.color
        set(v) { paint.color = v; invalidateSelf() }

    override fun onBoundsChange(bounds: Rect) {
        path = Sketch.path(kind, bounds.width().toFloat(), bounds.height().toFloat(), strokePx, seed, amt)
        path.offset(bounds.left.toFloat(), bounds.top.toFloat())
    }

    override fun draw(canvas: Canvas) {
        if (fill != null) {
            fillPaint.color = fill
            canvas.drawPath(path, fillPaint)
        }
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Lingkaran dari titik-titik (skin Dot Matrix). */
class DotRingDrawable(color: Int, private val dotPx: Float, private val gapPx: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = dotPx; this.color = color
        pathEffect = DashPathEffect(floatArrayOf(0.1f, gapPx), 0f)
    }
    var color: Int
        get() = paint.color
        set(v) { paint.color = v; invalidateSelf() }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val r = min(b.width(), b.height()) / 2f - dotPx
        canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), r, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
