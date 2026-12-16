package com.rakahub.ptt

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast

/**
 * Lanjutkan room langsung dari widget tanpa membuka aplikasi.
 * Android hanya mengizinkan layanan mikrofon dimulai dari layar yang terlihat, jadi layar
 * transparan ini muncul sekejap, menyambungkan PTT, lalu menutup diri.
 * Bila izin mikrofon belum ada, aplikasi dibuka supaya izinnya bisa diminta.
 */
class WidgetActionActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = PttPrefs.get(this)
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifOk = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (micOk && notifOk && PttPrefs.isComplete(p)) {
            p.edit().putBoolean(PttPrefs.KEY_PAUSED, false).apply()
            PttService.connect(this)
            Toast.makeText(this, "Menyambung ke room…", Toast.LENGTH_SHORT).show()
        } else {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .putExtra(PttWidget.EXTRA_RESUME, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        finish()
        overridePendingTransition(0, 0)
    }
}
