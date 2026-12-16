package com.example.eyeguardmini

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Menekan tombol "Join" di Google Meet secara otomatis saat panggilan masuk.
 *
 * Hanya aktif bila pengguna mengaktifkannya di Setelan > Aksesibilitas dan
 * sakelar "Terima otomatis panggilan Meet" di EyeGuardMini menyala.
 * Google Meet tidak menyediakan API resmi untuk ini, jadi caranya lewat
 * otomatisasi antarmuka — bisa berubah bila Meet memperbarui tampilannya.
 */
class MeetAutoJoinService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.packageName?.toString() != MEET_PACKAGE) return

        val enabled = getSharedPreferences(EyeGuardPrefs.PREFS, MODE_PRIVATE)
            .getBoolean(EyeGuardPrefs.KEY_AUTO_JOIN, true)
        if (!enabled) return

        val root = rootInActiveWindow ?: return
        clickFirstMatch(root)
    }

    private fun clickFirstMatch(node: AccessibilityNodeInfo) {
        val label = node.text?.toString() ?: node.contentDescription?.toString()
        if (label != null && JOIN_LABELS.any { label.contains(it, ignoreCase = true) }) {
            if (tryClick(node)) return
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            clickFirstMatch(child)
        }
    }

    private fun tryClick(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        repeat(4) {
            val candidate = current ?: return false
            if (candidate.isClickable) {
                return candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = candidate.parent
        }
        return false
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val MEET_PACKAGE = "com.google.android.apps.meetings"
        private val JOIN_LABELS = listOf(
            "Join now",
            "Bergabung sekarang",
            "Gabung sekarang",
            "Ask to join",
            "Minta untuk bergabung",
            "Join",
            "Ikuti"
        )
    }
}
