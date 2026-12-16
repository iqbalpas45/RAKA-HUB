package com.rakahub.ptt

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Update langsung dari aplikasi: cek rilis "raka-ptt" di GitHub, unduh RakaPTT.apk,
 * lalu buka layar pasang Android. APK ditandatangani dengan kunci yang sama, jadi terpasang di atas versi lama.
 */
object Updater {
    private const val API = "https://api.github.com/repos/iqbalpas45/RAKA-HUB/releases/tags/raka-ptt"
    private const val APK = "https://github.com/iqbalpas45/RAKA-HUB/releases/download/raka-ptt/RakaPTT.apk"
    private const val KEY_LAST_CHECK = "update_last_check"

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    val currentVersion: Int get() = BuildConfig.VERSION_CODE
    val currentName: String get() = BuildConfig.VERSION_NAME

    /** Nomor versi terbaru di GitHub, atau null bila gagal dicek. */
    suspend fun latestVersion(): Int? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(API).header("Accept", "application/vnd.github+json").build()
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val body = JSONObject(res.body?.string().orEmpty()).optString("body")
                Regex("1\\.0\\.(\\d+)").find(body)?.groupValues?.get(1)?.toIntOrNull()
            }
        } catch (e: Exception) { null }
    }

    /** Cek otomatis paling sering sekali per 6 jam; tampilkan tawaran bila ada versi baru. */
    suspend fun autoCheck(a: Activity) {
        val p = PttPrefs.get(a)
        val now = System.currentTimeMillis()
        if (now - p.getLong(KEY_LAST_CHECK, 0L) < 6 * 3600_000L) return
        p.edit().putLong(KEY_LAST_CHECK, now).apply()
        val latest = latestVersion() ?: return
        if (latest > currentVersion && !a.isFinishing) offer(a, latest)
    }

    /** Dipanggil dari tombol "Cek update". */
    suspend fun manualCheck(a: Activity) {
        Toast.makeText(a, "Mengecek update…", Toast.LENGTH_SHORT).show()
        val latest = latestVersion()
        if (a.isFinishing) return
        when {
            latest == null -> Toast.makeText(a, "Gagal mengecek update. Periksa internet.", Toast.LENGTH_LONG).show()
            latest > currentVersion -> offer(a, latest)
            else -> Toast.makeText(a, "Sudah versi terbaru ($currentName)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun offer(a: Activity, latest: Int) {
        AlertDialog.Builder(a)
            .setTitle("Update tersedia")
            .setMessage("Versi baru 1.0.$latest sudah siap (Anda memakai $currentName). Unduh dan pasang sekarang? Room dan nama Anda tetap tersimpan.")
            .setPositiveButton("Update") { _, _ -> startDownload(a) }
            .setNegativeButton("Nanti", null)
            .show()
    }

    private fun startDownload(a: Activity) {
        if (a is MainActivity) a.runUpdateDownload()
    }

    /** Unduh APK ke cache; onProgress dipanggil di thread latar (0..100, atau -1 bila ukuran tidak diketahui). */
    suspend fun download(a: Activity, onProgress: (Int) -> Unit): File? = withContext(Dispatchers.IO) {
        val dir = File(a.cacheDir, "updates").apply { mkdirs() }
        val out = File(dir, "RakaPTT.apk")
        try {
            http.newCall(Request.Builder().url(APK).build()).execute().use { res ->
                if (!res.isSuccessful) return@withContext null
                val body = res.body ?: return@withContext null
                val total = body.contentLength()
                var done = 0L
                var lastPct = -2
                body.byteStream().use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            done += n
                            val pct = if (total > 0) (done * 100 / total).toInt() else -1
                            if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                        }
                    }
                }
            }
            if (out.length() < 100_000L) null else out
        } catch (e: Exception) { null }
    }

    /** Buka layar pasang Android. Android 8+ perlu izin "pasang aplikasi tidak dikenal" sekali. */
    fun install(a: Activity, apk: File): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !a.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(a, "Izinkan Raka PTT memasang update, lalu tekan Cek update lagi.", Toast.LENGTH_LONG).show()
            try {
                a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}")))
            } catch (e: Exception) { }
            return false
        }
        val uri = FileProvider.getUriForFile(a, "${a.packageName}.files", apk)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try { a.startActivity(i); true } catch (e: Exception) { false }
    }
}
