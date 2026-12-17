package com.rakahub.ptt

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Minimap bundar bergaya neon untuk widget, layar bicara, dan popup panggilan.
 * Gambar peta dari OpenStreetMap (disimpan di HP agar tidak diunduh ulang), digelapkan,
 * lalu diberi titik: Anda (panah tosca), yang bicara (pink), anggota lain (kuning).
 * Hasilnya disimpan sebagai berkas agar widget bisa memakainya kapan saja.
 */
object MiniMap {
    data class Snapshot(val me: PttGeo.Loc?, val others: Map<String, PttGeo.Loc>, val focus: String?)

    private const val SIZE = 480
    private const val TILE = 256
    private const val UA = "RakaPTT/1.0 (+https://github.com/iqbalpas45/RAKA-HUB)"
    private val exec = Executors.newSingleThreadExecutor()
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
    }
    private val main = Handler(Looper.getMainLooper())

    private val _version = MutableStateFlow(0)
    /** Naik setiap kali gambar minimap baru selesai dibuat. */
    val version: StateFlow<Int> = _version.asStateFlow()

    @Volatile private var lastKey = ""

    fun file(ctx: Context) = File(ctx.filesDir, "minimap.png")

    fun load(ctx: Context): Bitmap? = try {
        file(ctx).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }
    } catch (e: Throwable) { null }

    /** Gambar ulang di latar belakang, lalu jalankan onDone di thread utama. */
    fun update(ctx: Context, snap: Snapshot, onDone: () -> Unit = {}) {
        val app = ctx.applicationContext
        val key = snap.toString()
        if (key == lastKey && file(app).exists()) return
        lastKey = key
        exec.execute {
            val bmp = try { render(app, snap) } catch (e: Throwable) { null } ?: return@execute
            try {
                val tmp = File(app.filesDir, "minimap.tmp")
                FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                tmp.renameTo(file(app))
            } catch (e: Exception) { return@execute }
            main.post {
                _version.value = _version.value + 1
                onDone()
            }
        }
    }

    // ---------- Web Mercator ----------

    private fun worldSize(z: Int) = TILE * 2.0.pow(z)
    private fun worldX(lon: Double, z: Int) = (lon + 180.0) / 360.0 * worldSize(z)
    private fun worldY(lat: Double, z: Int): Double {
        val s = sin(Math.toRadians(lat)).coerceIn(-0.9999, 0.9999)
        return (0.5 - ln((1 + s) / (1 - s)) / (4 * PI)) * worldSize(z)
    }

    private fun zoomFor(center: PttGeo.Loc, other: PttGeo.Loc?, r: Float): Int {
        if (other == null) return 16
        val d = max(PttGeo.distanceM(center, other), 60.0)
        val metersPerPxAtZ0 = 156_543.03 * cos(Math.toRadians(center.lat))
        return floor(log2(metersPerPxAtZ0 * r * 0.72 / d)).toInt().coerceIn(3, 17)
    }

    // ---------- Gambar ----------

    private val nightFilter = ColorMatrixColorFilter(ColorMatrix().apply {
        setSaturation(0f)
        postConcat(ColorMatrix(floatArrayOf(
            0.40f, 0f, 0f, 0f, -6f,
            0f, 0.50f, 0f, 0f, 0f,
            0f, 0f, 0.70f, 0f, 16f,
            0f, 0f, 0f, 1f, 0f
        )))
    })

    private fun render(ctx: Context, snap: Snapshot): Bitmap {
        val size = SIZE
        val r = size / 2f
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        val focusLoc = snap.focus?.let { snap.others[it] }
        val center = focusLoc ?: snap.me ?: snap.others.values.maxByOrNull { it.ts }

        val clip = Path().apply { addCircle(r, r, r - 4f, Path.Direction.CW) }
        c.save()
        c.clipPath(clip)
        p.color = 0xFF1E3550.toInt()
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), p)

        var tiles = 0
        if (center != null) {
            val z = zoomFor(center, if (focusLoc != null) snap.me else null, r)
            val left = worldX(center.lon, z) - r
            val top = worldY(center.lat, z) - r
            val n = 1 shl z
            val tp = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = nightFilter }
            for (ty in floor(top / TILE).toInt()..floor((top + size) / TILE).toInt()) {
                if (ty < 0 || ty >= n) continue
                for (tx in floor(left / TILE).toInt()..floor((left + size) / TILE).toInt()) {
                    val x = ((tx % n) + n) % n
                    val t = tile(ctx, z, x, ty) ?: continue
                    c.drawBitmap(t, (tx * TILE - left).toFloat(), (ty * TILE - top).toFloat(), tp)
                    tiles++
                }
            }
            if (tiles == 0) radarGrid(c, r)

            fun pos(l: PttGeo.Loc): PointF {
                var x = (worldX(l.lon, z) - left).toFloat()
                var y = (worldY(l.lat, z) - top).toFloat()
                val dx = x - r; val dy = y - r
                val d = sqrt(dx * dx + dy * dy)
                val lim = r * 0.86f
                if (d > lim) { x = r + dx / d * lim; y = r + dy / d * lim } // di luar peta: tempel di tepi
                return PointF(x, y)
            }

            val me = snap.me
            if (me != null && focusLoc != null) {
                val a = pos(me); val b = pos(focusLoc)
                p.style = Paint.Style.STROKE; p.strokeWidth = 5f; p.color = 0xFFFF3D8B.toInt()
                p.pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
                c.drawLine(a.x, a.y, b.x, b.y, p)
                p.pathEffect = null
            }
            p.style = Paint.Style.FILL
            for ((name, l) in snap.others) {
                if (name == snap.focus) continue
                val q = pos(l)
                p.color = 0xFFFFFFFF.toInt(); c.drawCircle(q.x, q.y, 13f, p)
                p.color = 0xFFFFC93C.toInt(); c.drawCircle(q.x, q.y, 9f, p)
            }
            if (focusLoc != null) {
                val q = pos(focusLoc)
                p.color = 0x55FF3D8B; c.drawCircle(q.x, q.y, 34f, p)
                p.color = 0xFFFFFFFF.toInt(); c.drawCircle(q.x, q.y, 19f, p)
                p.color = 0xFFFF3D8B.toInt(); c.drawCircle(q.x, q.y, 14f, p)
            }
            if (me != null) {
                val q = pos(me)
                val tri = Path().apply {
                    moveTo(q.x, q.y - 24f); lineTo(q.x + 17f, q.y + 18f); lineTo(q.x, q.y + 8f); lineTo(q.x - 17f, q.y + 18f); close()
                }
                p.color = 0xFF3EF0E8.toInt(); c.drawPath(tri, p)
                p.style = Paint.Style.STROKE; p.strokeWidth = 4f; p.color = 0xFFFFFFFF.toInt(); c.drawPath(tri, p)
                p.style = Paint.Style.FILL
            }
        } else {
            radarGrid(c, r)
            p.color = 0xFFBFF5F2.toInt(); p.textSize = 30f; p.textAlign = Paint.Align.CENTER
            c.drawText("menunggu lokasi", r, r + 10f, p)
        }
        if (tiles > 0) {
            p.color = 0xCC120A22.toInt(); p.textSize = 20f; p.textAlign = Paint.Align.CENTER
            c.drawText("© OpenStreetMap", r, size - 34f, p)
        }
        c.restore()

        // Bingkai neon + penanda utara
        p.style = Paint.Style.STROKE
        p.strokeWidth = 18f; p.color = 0xFFFF7A3D.toInt(); c.drawCircle(r, r, r - 10f, p)
        p.strokeWidth = 4f; p.color = 0x99120A22.toInt(); c.drawCircle(r, r, r - 22f, p)
        p.style = Paint.Style.FILL
        p.color = 0xFF120A22.toInt(); c.drawCircle(r, 26f, 24f, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 4f; p.color = 0xFFFFC93C.toInt(); c.drawCircle(r, 26f, 24f, p)
        p.style = Paint.Style.FILL; p.textSize = 30f; p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        c.drawText("U", r, 37f, p)
        return bmp
    }

    /** Pengganti peta saat gambar peta belum bisa diunduh: lingkaran radar. */
    private fun radarGrid(c: Canvas, r: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = 0xFF35506F.toInt() }
        for (k in 1..3) c.drawCircle(r, r, r * k / 3.6f, p)
        c.drawLine(r, 0f, r, 2 * r, p)
        c.drawLine(0f, r, 2 * r, r, p)
    }

    /** Satu kotak peta OSM; disimpan 30 hari di cache HP. */
    private fun tile(ctx: Context, z: Int, x: Int, y: Int): Bitmap? {
        val f = File(ctx.cacheDir, "tiles/$z/$x/$y.png")
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < 30L * 86_400_000L
        if (fresh) BitmapFactory.decodeFile(f.path)?.let { return it }
        return try {
            val req = Request.Builder().url("https://tile.openstreetmap.org/$z/$x/$y.png").header("User-Agent", UA).build()
            http.newCall(req).execute().use { res ->
                val bytes = if (res.isSuccessful) res.body?.bytes() else null
                if (bytes == null) {
                    if (f.exists()) BitmapFactory.decodeFile(f.path) else null
                } else {
                    f.parentFile?.mkdirs()
                    f.writeBytes(bytes)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
            }
        } catch (e: Exception) {
            if (f.exists()) BitmapFactory.decodeFile(f.path) else null
        }
    }
}
