package com.rakahub.ptt

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lokasi saat bicara: posisi HP sendiri (GPS dinyalakan sebentar saat tombol PTT ditekan),
 * hitung jarak/arah ke anggota lain, dan format koordinat.
 */
object PttGeo {
    data class Loc(val lat: Double, val lon: Double, val acc: Int, val ts: Long)

    private val _me = MutableStateFlow<Loc?>(null)
    /** Posisi terakhir HP ini yang diketahui. */
    val me: StateFlow<Loc?> = _me.asStateFlow()

    fun hasPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun Location.toLoc() = Loc(latitude, longitude, accuracy.roundToInt(), time)

    private fun remember(l: Loc) {
        if ((_me.value?.ts ?: 0L) <= l.ts) _me.value = l
    }

    /** Posisi terakhir yang tersimpan di HP, tanpa menyalakan GPS. */
    @SuppressLint("MissingPermission")
    fun lastKnown(ctx: Context): Loc? {
        if (!hasPermission(ctx)) return _me.value
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return _me.value
        val best = try {
            lm.getProviders(true).mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (e: Exception) { null } }
                .maxByOrNull { it.time }
        } catch (e: Exception) { null }
        best?.toLoc()?.let { remember(it) }
        return _me.value
    }

    /**
     * Posisi untuk dikirim saat bicara. Langsung memakai posisi terakhir (bila ada), lalu bila posisi itu
     * sudah lama atau kurang tepat, menyalakan GPS sekali (paling lama 30 detik) dan mengirim yang baru.
     */
    @SuppressLint("MissingPermission")
    fun fetch(ctx: Context, onLoc: (Loc) -> Unit) {
        if (!hasPermission(ctx)) return
        val last = lastKnown(ctx)
        if (last != null) onLoc(last)
        if (last != null && System.currentTimeMillis() - last.ts < 90_000 && last.acc <= 30) return
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val provider = when {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> return
        }
        val main = Handler(Looper.getMainLooper())
        var done = false
        val deliver: (Location?) -> Unit = { l ->
            if (l != null && !done) {
                done = true
                val x = l.toLoc()
                remember(x)
                onLoc(x)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val cs = CancellationSignal()
                lm.getCurrentLocation(provider, cs, ctx.mainExecutor) { deliver(it) }
                main.postDelayed({ cs.cancel() }, 30_000)
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) { deliver(location) }
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                }
                @Suppress("DEPRECATION")
                lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                main.postDelayed({ lm.removeUpdates(listener) }, 30_000)
            }
        } catch (e: Exception) { }
    }

    // ---------- Jarak, arah, format ----------

    private fun rad(d: Double) = Math.toRadians(d)

    fun distanceM(a: Loc, b: Loc): Double {
        val dLat = rad(b.lat - a.lat)
        val dLon = rad(b.lon - a.lon)
        val h = sin(dLat / 2) * sin(dLat / 2) + cos(rad(a.lat)) * cos(rad(b.lat)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * 6_371_000.0 * atan2(sqrt(h), sqrt(1 - h))
    }

    fun bearingDeg(a: Loc, b: Loc): Double {
        val y = sin(rad(b.lon - a.lon)) * cos(rad(b.lat))
        val x = cos(rad(a.lat)) * sin(rad(b.lat)) - sin(rad(a.lat)) * cos(rad(b.lat)) * cos(rad(b.lon - a.lon))
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    private val DIRS = listOf("U", "TL", "T", "TG", "S", "BD", "B", "BL")
    fun direction(deg: Double): String = DIRS[(((deg + 22.5) % 360) / 45).toInt().coerceIn(0, 7)]

    private val ID = Locale.forLanguageTag("id-ID")

    fun fmtDistance(m: Double): String =
        if (m < 1000) "${m.roundToInt()} m" else String.format(ID, "%.1f km", m / 1000)

    fun ago(ts: Long): String {
        val s = (System.currentTimeMillis() - ts) / 1000
        return when {
            s < 60 -> "baru saja"
            s < 3600 -> "${s / 60} mnt lalu"
            s < 86_400 -> "${s / 3600} jam lalu"
            else -> "${s / 86_400} hari lalu"
        }
    }

    /** Mis. "1,2 km · TL · ±5 m · baru saja". */
    fun describe(me: Loc?, other: Loc): String = buildString {
        if (me != null) {
            append(fmtDistance(distanceM(me, other))).append(" · ").append(direction(bearingDeg(me, other))).append(" · ")
        }
        append("±").append(other.acc).append(" m · ").append(ago(other.ts))
    }

    fun coord(l: Loc): String = String.format(Locale.US, "%.5f, %.5f", l.lat, l.lon)

    /** Buka posisi di aplikasi peta (Google Maps, OsmAnd, dll.). */
    fun mapIntent(name: String, l: Loc): Intent {
        val ll = String.format(Locale.US, "%.6f,%.6f", l.lat, l.lon)
        return Intent(Intent.ACTION_VIEW, Uri.parse("geo:$ll?q=$ll(${Uri.encode(name)})"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
