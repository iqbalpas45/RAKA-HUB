package com.rakahub.ptt

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/**
 * Tombol XCover / PTT di HP Samsung rugged (Galaxy XCover dll).
 * Samsung mengirim siaran Knox setiap tombol ditekan dan dilepas; kita pakai sebagai tombol bicara.
 * Hanya aktif kalau pemilik HP menyalakan "Tombol XCover" di pengaturan Raka PTT,
 * dan hanya saat room sedang tersambung (bicara tetap berbunyi bip dan tampil ON AIR).
 */
class HardKeyReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) = handle(ctx, intent)

    companion object {
        const val ACTION = "com.samsung.android.knox.intent.action.HARD_KEY_REPORT"
        private const val EXTRA_CODE = "com.samsung.android.knox.intent.extra.KEY_CODE"
        private const val EXTRA_TYPE_NEW = "com.samsung.android.knox.intent.extra.KEY_REPORT_TYPE_NEW"
        private const val EXTRA_TYPE = "com.samsung.android.knox.intent.extra.KEY_REPORT_TYPE"
        private const val PRESS = 1
        private const val RELEASE = 2

        // Siaran bisa datang dua kali (penerima di manifest + di layanan): abaikan yang kembar
        private var lastType = 0
        private var lastAt = 0L

        fun handle(ctx: Context, intent: Intent) {
            if (intent.action != ACTION) return
            val p = PttPrefs.get(ctx)
            if (!p.getBoolean(PttPrefs.KEY_XCOVER, false)) return
            if (intent.getIntExtra(EXTRA_CODE, 0) != PttPrefs.KEYCODE_XCOVER) return
            val type = intent.getIntExtra(EXTRA_TYPE_NEW, intent.getIntExtra(EXTRA_TYPE, -1))
            val now = SystemClock.uptimeMillis()
            if (type == lastType && now - lastAt < 250) return
            lastType = type; lastAt = now
            if (!PttService.state.value.connected) return
            val slotB = p.getBoolean(PttPrefs.KEY_SLOT_B, false) && PttPrefs.second(p).isNotEmpty()
            when (type) {
                PRESS -> if (slotB) PttService.pressTalkSecond() else PttService.pressTalk()
                RELEASE -> PttService.releaseTalk()
            }
        }
    }
}
