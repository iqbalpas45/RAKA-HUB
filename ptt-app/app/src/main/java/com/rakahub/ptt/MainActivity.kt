package com.rakahub.ptt

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

/**
 * Raka PTT: walkie-talkie keluarga. Satu layar yang isinya berganti (mulai, room, gabung, bicara),
 * dengan dua skin: Doodle (coretan warna-warni) dan Dot Matrix (titik-titik di atas gradasi hangat).
 */
class MainActivity : ComponentActivity() {

    private lateinit var prefs: SharedPreferences
    private val http = OkHttpClient()
    private var screen = "start"
    private var prefillCode: String = ""
    private var prefillRoom: String = ""

    // ---------- Scan QR undangan ----------

    private var onScan: ((String) -> Unit)? = null
    private val scanQr = registerForActivityResult(ScanContract()) { r ->
        val t = r.contents
        if (t != null) onScan?.invoke(t)
    }

    private fun startScan(then: (String) -> Unit) {
        onScan = then
        scanQr.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Arahkan kamera ke QR undangan Raka PTT")
                .setBeepEnabled(false)
                .setOrientationLocked(false)
        )
    }

    /** Ambil kode room (dan alamat server bila ada) dari isi QR: link undangan, rakaptt://, atau kode saja. */
    private fun readInvite(t: String): String? {
        Regex("[?#&]s=([^&#]+)").find(t)?.groupValues?.get(1)?.let { Uri.decode(it).trim() }
            ?.takeIf { PttPrefs.isServerValid(it) }
            ?.let { prefs.edit().putString(PttPrefs.KEY_SERVER, it).apply() }
        val raw = Regex("[?#&]c=([A-Za-z0-9-]+)").find(t)?.groupValues?.get(1) ?: t
        val code = PttPrefs.normalizeCode(raw).takeIf { PttPrefs.isCodeValid(it) } ?: return null
        Regex("[?#&]n=([^&#]+)").find(t)?.groupValues?.get(1)
            ?.let { PttPrefs.suggestRoomName(prefs, code, Uri.decode(it)) }
        return code
    }

    // Bagian layar bicara yang diperbarui dari keadaan PttService
    private var talkView: TalkButtonView? = null
    private var pauseIcon: View? = null
    private var playIcon: View? = null
    private var pausedBanner: View? = null
    private var pausedLook: Boolean? = null
    private var secondView: TextView? = null
    private var hintView: TextView? = null
    private var statusView: TextView? = null
    private var onlineView: TextView? = null
    private var membersBox: LinearLayout? = null
    private var mapView: android.widget.ImageView? = null
    private var mapInfo: TextView? = null
    private var mapShownVersion = -1
    private var lastMembers: List<String>? = null
    private var lastTalker: String? = null
    private var lastMeTalking = false

    // Satu tema saja: "Neon Tropis" (kode lama skin Doodle tetap ada tapi tidak dipakai)
    private val doodle = false

    // ---------- Warna & huruf ----------

    private val white = 0xFFFFF4FA.toInt()
    private val muted = 0xFFC9A6D9.toInt()
    private val orange = 0xFFFF3D8B.toInt()   // aksen utama: pink neon
    private val card = 0xFF22123A.toInt()
    private val peachInk = 0xFFFFE3F1.toInt() // teks terang di atas latar senja
    private val neonCyan = 0xFF3EF0E8.toInt()

    private val fontDoto by lazy { Typeface.create("sans-serif-condensed", Typeface.BOLD_ITALIC) }
    private val fontMono by lazy { Typeface.create("sans-serif-condensed", Typeface.NORMAL) }
    private val fontMonoBold by lazy { Typeface.create("sans-serif-condensed", Typeface.BOLD) }
    private val fontHand by lazy { font("fonts/GochiHand.ttf", Typeface.DEFAULT) }

    private fun font(path: String, fallback: Typeface): Typeface =
        try { Typeface.createFromAsset(assets, path) } catch (e: Exception) { fallback }

    private fun dp(v: Float) = v * resources.displayMetrics.density
    private fun dpi(v: Int) = dp(v.toFloat()).toInt()

    private val askLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val ok = res.values.any { it } || PttGeo.hasPermission(this)
        val code = PttPrefs.code(prefs)
        PttPrefs.setShareLoc(prefs, code, ok)
        if (ok) {
            toast("Lokasi dibagikan saat Anda bicara di room ini")
            // Sambung ulang agar layanan juga boleh memakai lokasi saat bicara dari widget
            if (PttService.state.value.running) PttService.connect(this)
        } else toast("Izin lokasi ditolak: lokasi tidak dibagikan")
        renderMap()
    }

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            PttService.connect(this)
        } else {
            toast("Izin mikrofon diperlukan untuk bicara")
        }
    }

    // ---------- Siklus hidup ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = PttPrefs.get(this)
        if (!handleInvite(intent)) {
            if (PttPrefs.hasFamily(prefs) && PttPrefs.name(prefs).isNotEmpty()) showTalk() else showStart()
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PttService.state.collect { render(it) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PttService.second.collect { renderSecond(it) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                MiniMap.version.collect { renderMap() }
            }
        }
        lifecycleScope.launch { Updater.autoCheck(this@MainActivity) }
        resumeFromWidget(intent)
    }

    /** Tombol "▶ Lanjut" di widget: buka layar room dan sambungkan lagi. */
    private fun resumeFromWidget(i: Intent?) {
        if (i?.getBooleanExtra(PttWidget.EXTRA_PICK_SECOND, false) == true) {
            i.removeExtra(PttWidget.EXTRA_PICK_SECOND)
            if (PttPrefs.hasFamily(prefs) && PttPrefs.name(prefs).isNotEmpty()) {
                if (screen != "talk") showTalk()
                pickSecond()
            }
            return
        }
        if (i?.getBooleanExtra(PttWidget.EXTRA_RESUME, false) != true) return
        i.removeExtra(PttWidget.EXTRA_RESUME)
        if (!PttPrefs.hasFamily(prefs) || PttPrefs.name(prefs).isEmpty()) return
        prefs.edit().putBoolean(PttPrefs.KEY_PAUSED, false).apply()
        showTalk()
    }

    // ---------- Update langsung dari aplikasi ----------

    private fun updateLink(): View = body("Cek update · versi ${Updater.currentName}",
        if (doodle) 0xFF1EA7FF.toInt() else muted).apply {
        gravity = Gravity.CENTER
        setPadding(0, dpi(10), 0, dpi(10))
        isClickable = true
        setOnClickListener { lifecycleScope.launch { Updater.manualCheck(this@MainActivity) } }
    }

    fun runUpdateDownload() {
        val msg = TextView(this).apply {
            setPadding(dpi(24), dpi(16), dpi(24), 0)
            textSize = 16f
            text = "Mengunduh… 0%"
        }
        val dlg = AlertDialog.Builder(this).setTitle("Update Raka PTT").setView(msg).setCancelable(false).show()
        lifecycleScope.launch {
            val apk = Updater.download(this@MainActivity) { pct ->
                runOnUiThread { msg.text = if (pct >= 0) "Mengunduh… $pct%" else "Mengunduh…" }
            }
            dlg.dismiss()
            if (apk == null) { toast("Unduhan gagal. Coba lagi nanti."); return@launch }
            Updater.install(this@MainActivity, apk)
        }
    }

    override fun onResume() {
        super.onResume()
        // Tanya izin popup panggilan setelah pertanyaan baterai, supaya dua layar pengaturan tidak bertabrakan
        if (screen == "talk" && prefs.getBoolean("asked_battery", false)) askFullScreenOnce()
    }

    /** Android 14+: popup "panggilan masuk" layar penuh perlu izin khusus dari pengguna. */
    private fun askFullScreenOnce() {
        if (Build.VERSION.SDK_INT < 34 || prefs.getBoolean("asked_fsi", false)) return
        val nm = getSystemService(android.app.NotificationManager::class.java)
        if (nm.canUseFullScreenIntent()) return
        prefs.edit().putBoolean("asked_fsi", true).apply()
        AlertDialog.Builder(this)
            .setTitle("Izinkan popup panggilan?")
            .setMessage("Supaya saat keluarga bicara muncul layar seperti telepon masuk (juga saat layar terkunci), izinkan Raka PTT memakai notifikasi layar penuh.")
            .setPositiveButton("Buka pengaturan") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
                } catch (e: Exception) { }
            }
            .setNegativeButton("Nanti", null)
            .show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleInvite(intent)
        resumeFromWidget(intent)
    }

    /** rakaptt://join?c=KODE&s=wss://server dari link undangan. */
    private fun handleInvite(i: Intent?): Boolean {
        val data: Uri = i?.data ?: return false
        if (data.scheme != "rakaptt") return false
        val code = PttPrefs.normalizeCode(data.getQueryParameter("c").orEmpty())
        val srv = data.getQueryParameter("s").orEmpty()
        if (PttPrefs.isServerValid(srv)) prefs.edit().putString(PttPrefs.KEY_SERVER, srv).apply()
        prefillCode = code
        prefillRoom = PttPrefs.cleanRoomName(data.getQueryParameter("n"))
        showJoin()
        return true
    }

    /** Tombol volume bawah, tombol XCover, atau tombol fisik pilihan pengguna = tombol bicara. */
    private fun isPttKey(keyCode: Int): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return true
        if (keyCode == PttPrefs.KEYCODE_XCOVER && prefs.getBoolean(PttPrefs.KEY_XCOVER, false)) return true
        val custom = prefs.getInt(PttPrefs.KEY_PTT_KEY, 0)
        return custom != 0 && keyCode == custom
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isPttKey(keyCode) && screen == "talk" && PttService.state.value.connected) {
            if (event.repeatCount == 0) { talkView?.held = true; pressSlot() }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isPttKey(keyCode) && screen == "talk" && PttService.state.value.connected) {
            talkView?.held = false
            PttService.releaseTalk()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!goBack()) @Suppress("DEPRECATION") super.onBackPressed()
    }

    /** Kembali satu layar di dalam aplikasi; false kalau sudah di layar pertama. */
    private fun goBack(): Boolean {
        when (screen) {
            "room" -> if (PttPrefs.hasFamily(prefs)) showTalk() else showStart()
            "join" -> showStart()
            else -> return false
        }
        return true
    }

    // ---------- Kerangka layar ----------

    private fun frame(): Pair<ScrollView, LinearLayout> {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            background = if (doodle) GradientDrawable().apply { setColor(Color.BLACK) } else GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF120624.toInt(), 0xFF35104F.toInt(), 0xFF7E1C68.toInt(), 0xFFB8336A.toInt(), 0xFF3A0F4D.toInt(), 0xFF140820.toInt())
            )
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(22), dpi(18), dpi(22), dpi(24))
        }
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        window.statusBarColor = if (doodle) Color.BLACK else 0xFF120624.toInt()
        window.navigationBarColor = if (doodle) Color.BLACK else 0xFF140820.toInt()
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false
        return scroll to col
    }

    private fun show(name: String, root: View) {
        screen = name
        // Layar bicara baru saja mengisi referensi tampilannya sendiri: jangan dihapus.
        if (name != "talk") {
            talkView = null; pauseIcon = null; playIcon = null; pausedBanner = null; secondView = null
            hintView = null; statusView = null; onlineView = null; membersBox = null
            mapView = null; mapInfo = null
            titleView = null; tabA = null; tabB = null; dotA = null; dotB = null; handsBadge = null
            panelView = null; dockHands = null; dockSet = null; dockSwapLabel = null
            handsBtns = emptyList(); sensBtns = emptyList(); sensBox = null
            keyValue = null; xcoverValue = null; secondValue = null
        }
        mapShownVersion = -1
        pausedLook = null
        lastMembers = null // paksa daftar anggota digambar ulang di layar baru
        setContentView(root)
    }

    private fun spacer(h: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dpi(h)) }
    private fun grow() = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, 0, 1f) }

    private fun LinearLayout.add(v: View, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, topDp: Int = 0, w: Int = ViewGroup.LayoutParams.MATCH_PARENT): View {
        addView(v, LinearLayout.LayoutParams(w, h).apply { topMargin = dpi(topDp) })
        return v
    }

    private fun text(s: String, sp: Float, color: Int, tf: Typeface, caps: Boolean = false) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        typeface = tf
        isAllCaps = caps
        setLineSpacing(0f, 1.15f)
    }

    /** Teks besar: huruf titik (Dot) atau huruf doodle. */
    private fun display(s: String, sizeDp: Float, color: Int = peachInk, offset: Int = 0, single: Int? = null): View =
        if (doodle) DoodleTextView(this).apply { text = s; sizePx = dp(sizeDp); this.offset = offset; this.single = single; contentDescription = s }
        else text(s, sizeDp * 0.85f, color, fontDoto).apply {
            letterSpacing = 0.02f
            setShadowLayer(dp(12f), 0f, 0f, 0xDDFF3D8B.toInt()) // pendar neon
        }

    private fun body(s: String, color: Int = if (doodle) 0xFFBDBDBD.toInt() else peachInk) =
        if (doodle) text(s, 19f, color, fontHand) else text(s, 13f, color, fontMono)

    private fun label(s: String) =
        if (doodle) text(s, 18f, 0xFFBDBDBD.toInt(), fontHand)
        else text(s, 12f, muted, fontMonoBold, caps = true).apply { letterSpacing = 0.06f }

    /** Kartu gelap (Dot) atau wadah polos (Doodle). */
    private fun box(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (!doodle) {
            background = GradientDrawable().apply { setColor(0xE622123A.toInt()); cornerRadius = dp(22f); setStroke(dpi(1), 0x66FF3D8B) }
            setPadding(dpi(18), dpi(16), dpi(18), dpi(18))
            elevation = dp(8f)
        }
    }

    private fun button(s: String, color: Int, filled: Boolean, seed: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = s
            gravity = Gravity.CENTER
            isClickable = true; isFocusable = true
            minHeight = dpi(58)
            setPadding(dpi(18), dpi(10), dpi(18), dpi(10))
            if (doodle) {
                typeface = fontHand
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
                setTextColor(if (filled) Color.BLACK else Color.WHITE)
                background = SketchDrawable("pill", color, if (filled) color else null, dp(2f), seed)
            } else {
                typeface = fontMonoBold
                isAllCaps = true
                letterSpacing = 0.04f
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(if (filled) card else white)
                background = GradientDrawable().apply { setColor(if (filled) color else card); cornerRadius = dp(22f) }
            }
            setOnClickListener { onClick() }
        }

    private fun input(value: String, hint: String, big: Boolean, seed: Int): EditText = EditText(this).apply {
        setText(value)
        this.hint = hint
        setSingleLine()
        minHeight = dpi(if (big) 64 else 58)
        setPadding(dpi(20), 0, dpi(20), 0)
        if (doodle) {
            typeface = fontHand
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (big) 27f else 24f)
            setTextColor(Color.WHITE); setHintTextColor(0xFF6B6B6B.toInt())
            background = SketchDrawable("pill", 0xFF5A5A5A.toInt(), null, dp(1.8f), seed)
        } else {
            typeface = fontDoto
            if (Build.VERSION.SDK_INT >= 26) fontVariationSettings = "'wght' 900"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (big) 26f else 26f)
            setTextColor(white); setHintTextColor(0xFF8C6FA3.toInt())
            background = GradientDrawable().apply {
                setColor(0xFF1A0C2E.toInt()); cornerRadius = dp(14f)
                setStroke(dpi(2), 0xFFFF3D8B.toInt())
            }
        }
    }

    /** Tombol ikon kecil bulat (kembali, undang, ganti skin). */
    private fun iconButton(kind: String, desc: String, seed: Int, onClick: () -> Unit): View = View(this).apply {
        contentDescription = desc
        isClickable = true; isFocusable = true
        background = iconBg(kind, seed, null)
        setOnClickListener { onClick() }
    }

    /** Latar tombol ikon; fill != null = tombol berwarna penuh (mis. kuning saat room dijeda). */
    private fun iconBg(kind: String, seed: Int, fill: Int?): android.graphics.drawable.Drawable {
        val iconColor = if (fill != null) 0xFF1A1600.toInt() else if (doodle) Color.WHITE else white
        return if (doodle) android.graphics.drawable.LayerDrawable(arrayOf(
            SketchDrawable("circle", fill ?: 0xFF5A5A5A.toInt(), fill, dp(if (fill != null) 2.4f else 1.6f), seed),
            SketchDrawable(kind, iconColor, null, dp(2.6f), seed + 1)
        )).apply { setLayerInset(1, dpi(13), dpi(13), dpi(13), dpi(13)) }
        else android.graphics.drawable.LayerDrawable(arrayOf(
            GradientDrawable().apply { setColor(fill ?: card); cornerRadius = dp(16f) },
            SketchDrawable(kind, iconColor, null, dp(2.4f), seed + 1, 0f)
        )).apply { setLayerInset(1, dpi(13), dpi(13), dpi(13), dpi(13)) }
    }

    private val pausedYellow = 0xFFFFD60A.toInt()

    private fun row(vararg views: View, gravity: Int = Gravity.CENTER_VERTICAL): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        this.gravity = gravity
        views.forEach { addView(it) }
    }

    private fun sized(v: View, wDp: Int, hDp: Int): View { v.layoutParams = LinearLayout.LayoutParams(dpi(wDp), dpi(hDp)); return v }

    /** Pilihan skin sudah dihapus: hanya satu tema. */
    private fun skinToggle(): View = View(this).apply { visibility = View.GONE }

    @Suppress("unused")
    private fun skinToggleOld(): View = row(
        sized(iconButton("palette", "Ganti skin", 70) { switchSkin() }, 48, 48),
        text(if (doodle) "  Skin: Doodle" else "  SKIN: DOT", if (doodle) 18f else 12f, if (doodle) 0xFFBDBDBD.toInt() else peachInk,
            if (doodle) fontHand else fontMonoBold).apply { setOnClickListener { switchSkin() } }
    )

    private fun switchSkin() {
        prefs.edit().putString(PttPrefs.KEY_SKIN, if (doodle) PttPrefs.SKIN_DOT else PttPrefs.SKIN_DOODLE).apply()
        when (screen) {
            "talk" -> showTalk()
            "room" -> showRoom()
            "join" -> showJoin()
            else -> showStart()
        }
    }

    // ---------- Layar 1: mulai ----------

    private fun showStart() {
        val (root, col) = frame()
        col.add(row(skinToggle(), gravity = Gravity.END or Gravity.CENTER_VERTICAL))
        if (doodle) {
            val hero = FrameLayout(this).apply {
                background = SketchDrawable("circle", 0xFF4A4A4A.toInt(), null, dp(1.6f), 2)
                setOnLongClickListener { askServer(); true }
            }
            val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            inner.addView(display("RAKA", 60f))
            inner.addView(display("PTT", 34f, offset = 4))
            hero.addView(inner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            col.add(hero, dpi(260), 8, dpi(260)).let { (it.layoutParams as LinearLayout.LayoutParams).gravity = Gravity.CENTER_HORIZONTAL }
            col.add(text("Walkie-talkie keluarga, cukup satu tombol.", 29f, Color.WHITE, fontHand), topDp = 18)
        } else {
            col.add(display("RAKA PTT", 60f).apply { setOnLongClickListener { askServer(); true } }, topDp = 18)
            col.add(text("Walkie-talkie keluarga", 21f, neonCyan, fontDoto).apply {
                if (Build.VERSION.SDK_INT >= 26) fontVariationSettings = "'wght' 700"
            }, topDp = 4)
            col.add(body("●  Siap terhubung"), topDp = 8)
        }

        val nameBox = box()
        nameBox.add(label(if (doodle) "Nama Anda" else "01  Nama Anda"))
        val name = input(PttPrefs.name(prefs), "Contoh: Ayah", false, 8).apply {
            filters = arrayOf(InputFilter.LengthFilter(20))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        nameBox.add(name, topDp = 8)
        col.add(nameBox, topDp = 22)

        col.addView(grow())
        col.addView(spacer(24))
        col.add(button("Buat room keluarga", if (doodle) 0xFFFF9F1C.toInt() else orange, true, 11) {
            if (saveName(name)) createRoom()
        })
        col.add(button("Gabung pakai kode", if (doodle) Color.WHITE else card, false, 13) {
            if (saveName(name)) showJoin()
        }, topDp = 12)
        col.add(button("Scan QR undangan", if (doodle) 0xFF1EA7FF.toInt() else card, false, 15) {
            if (saveName(name)) startScan { t ->
                val c = readInvite(t)
                if (c != null) switchTo(c) else toast("QR ini bukan undangan Raka PTT")
            }
        }, topDp = 12)
        val saved = PttPrefs.rooms(prefs)
        if (saved.isNotEmpty()) {
            col.add(button(if (saved.size == 1) "Masuk lagi ke ${PttPrefs.roomLabel(prefs, saved[0])}" else "Masuk ke room tersimpan (${saved.size})",
                if (doodle) 0xFF2ECC71.toInt() else card, false, 17) {
                if (saveName(name)) { if (saved.size == 1) switchTo(saved[0]) else pickRoom() }
            }, topDp = 12)
            if (saved.size == 1) col.add(body("Kode ${PttPrefs.prettyCode(saved[0])}", if (doodle) 0xFF8F8F8F.toInt() else muted)
                .apply { gravity = Gravity.CENTER }, topDp = 4)
        }
        col.add(body("Hanya pemegang kode undangan yang bisa masuk room Anda.",
            if (doodle) 0xFF8F8F8F.toInt() else muted), topDp = 14)
        col.add(updateLink(), topDp = 4)
        show("start", root)
    }

    private fun saveName(field: EditText): Boolean {
        val n = field.text.toString().trim()
        if (n.isEmpty()) { field.error = "Isi nama dulu"; field.requestFocus(); return false }
        prefs.edit().putString(PttPrefs.KEY_NAME, n).apply()
        return true
    }

    // ---------- Layar 2: room siap / undang ----------

    private fun showRoom() {
        val code = PttPrefs.code(prefs)
        val srv = PttPrefs.server(prefs)
        val roomName = PttPrefs.roomName(prefs, code)
        val (root, col) = frame()
        col.add(row(sized(iconButton("back", "Kembali", 21) { goBack() }, 50, 50)))
        if (doodle) {
            col.add(text("Room \"${PttPrefs.roomLabel(prefs, code)}\" sudah siap.", 30f, Color.WHITE, fontHand), topDp = 16)
            col.add(body("Bagikan link undangan. Yang mengetuknya langsung masuk."), topDp = 4)
        } else {
            col.add(display(PttPrefs.roomLabel(prefs, code).uppercase(), 40f), topDp = 16)
            col.add(body("Kirim link undangan ke grup WhatsApp keluarga."), topDp = 4)
        }

        val qrBox = box().apply { gravity = Gravity.CENTER_HORIZONTAL }
        if (!doodle) qrBox.add(label("01  Pindai untuk gabung"))
        val qr = QrView(this).apply {
            dots = !doodle
            onColor = Color.WHITE
            accent = if (doodle) Color.WHITE else orange
            offColor = if (doodle) Color.TRANSPARENT else 0xFF2E1A48.toInt()
            content = PttPrefs.inviteLink(code, srv, roomName)
            contentDescription = "Kode QR undangan"
        }
        qrBox.add(qr, dpi(190), 12, dpi(190))
        col.add(qrBox, topDp = 18)

        val codeBox = box()
        codeBox.add(label(if (doodle) "Kode undangan" else "02  Kode undangan"))
        if (doodle) {
            val chunks = code.chunked(4)
            val r = row(gravity = Gravity.CENTER)
            chunks.forEachIndexed { i, c -> r.addView(display(c, 34f, offset = i * 2)) }
            codeBox.add(r, topDp = 4)
        } else {
            codeBox.add(display(PttPrefs.prettyCode(code), 30f, white), topDp = 8)
        }
        codeBox.add(button("Salin kode", if (doodle) 0xFF5A5A5A.toInt() else 0xFF2E1A48.toInt(), false, 24) {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("Kode undangan", PttPrefs.prettyCode(code)))
            toast("Kode disalin")
        }, topDp = 10)
        col.add(codeBox, topDp = 12)
        col.add(button(if (roomName.isEmpty()) "Beri nama room" else "Ganti nama room",
            if (doodle) 0xFF5A5A5A.toInt() else card, false, 26) { askRoomName(code) { showRoom() } }, topDp = 12)

        col.addView(grow())
        col.addView(spacer(18))
        col.add(button("Bagikan link undangan", if (doodle) 0xFF2ECC71.toInt() else orange, true, 28) { share(code, srv) })
        col.add(button("Masuk ke room", if (doodle) Color.WHITE else card, false, 30) { showTalk() }, topDp = 12)
        show("room", root)
    }

    private fun share(code: String, srv: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, PttPrefs.inviteText(code, srv, PttPrefs.roomName(prefs, code)))
        startActivity(Intent.createChooser(send, "Bagikan undangan"))
    }

    // ---------- Layar 3: gabung ----------

    private fun showJoin() {
        val (root, col) = frame()
        col.add(row(sized(iconButton("back", "Kembali", 31) { goBack() }, 50, 50)))
        col.add(display("GABUNG", 48f, offset = 3), topDp = 16)
        col.add(body("Ketik kode dari orang tua. Kalau dapat link undangan, cukup ketuk link itu."), topDp = 8)

        val needName = PttPrefs.name(prefs).isEmpty()
        val nameField = input(PttPrefs.name(prefs), "Nama Anda", false, 39)
        if (needName) {
            val nb = box()
            nb.add(label(if (doodle) "Nama Anda" else "01  Nama Anda"))
            nb.add(nameField, topDp = 8)
            col.add(nb, topDp = 18)
        }

        val cb = box()
        cb.add(label(if (doodle) "Kode undangan" else (if (needName) "02" else "01") + "  Kode undangan"))
        val codeField = input(
            if (prefillCode.isNotEmpty()) PttPrefs.prettyCode(prefillCode) else "", "K7QM-4XRP-9TBW", true, 33
        ).apply {
            gravity = Gravity.CENTER
            filters = arrayOf(InputFilter.AllCaps(), InputFilter.LengthFilter(16))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        cb.add(codeField, topDp = 10)
        cb.add(label(if (doodle) "Nama room (boleh dikosongkan)" else "Nama room · opsional"), topDp = 14)
        val roomField = input(prefillRoom, "Contoh: Keluarga Raka", false, 34).apply {
            filters = arrayOf(InputFilter.LengthFilter(PttPrefs.ROOM_NAME_MAX))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        cb.add(roomField, topDp = 8)
        val check = body("", if (doodle) 0xFF2ECC71.toInt() else 0xFF6FD99A.toInt())
        cb.add(check, topDp = 8)
        fun validate() {
            val c = PttPrefs.normalizeCode(codeField.text.toString())
            check.text = when {
                c.isEmpty() -> ""
                PttPrefs.isCodeValid(c) -> "✓ Kode lengkap, siap gabung"
                c.length < PttPrefs.CODE_LEN -> "${PttPrefs.CODE_LEN - c.length} huruf lagi"
                else -> "Kode tidak dikenali"
            }
        }
        codeField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = validate()
        })
        validate()
        cb.add(button("Tempel dari clipboard", if (doodle) 0xFF5A5A5A.toInt() else 0xFF2E1A48.toInt(), false, 35) {
            val clip = getSystemService(ClipboardManager::class.java).primaryClip
            val t = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            val found = Regex("[2-9A-HJKMNP-Z]{4}-?[2-9A-HJKMNP-Z]{4}-?[2-9A-HJKMNP-Z]{4}").find(t.uppercase())?.value
            if (found != null) codeField.setText(PttPrefs.prettyCode(PttPrefs.normalizeCode(found))) else toast("Tidak ada kode di clipboard")
        }, topDp = 10)
        cb.add(button("Scan QR undangan", if (doodle) 0xFF1EA7FF.toInt() else 0xFF2E1A48.toInt(), false, 36) {
            startScan { t ->
                val c = readInvite(t)
                if (c != null) {
                    codeField.setText(PttPrefs.prettyCode(c))
                    if (roomField.text.isBlank()) roomField.setText(PttPrefs.roomName(prefs, c))
                } else toast("QR ini bukan undangan Raka PTT")
            }
        }, topDp = 10)
        col.add(cb, topDp = 14)

        col.addView(grow())
        col.addView(spacer(18))
        val who = PttPrefs.name(prefs).ifEmpty { "anggota" }
        col.add(button("Gabung sebagai $who", if (doodle) 0xFF1EA7FF.toInt() else orange, true, 37) {
            if (needName && !saveName(nameField)) return@button
            val c = PttPrefs.normalizeCode(codeField.text.toString())
            if (!PttPrefs.isCodeValid(c)) { toast("Kode undangan harus 12 huruf"); return@button }
            prefillCode = ""; prefillRoom = ""
            val rn = PttPrefs.cleanRoomName(roomField.text.toString())
            if (rn.isNotEmpty()) PttPrefs.setRoomName(prefs, c, rn)
            switchTo(c)
        })
        show("join", root)
    }

    // ---------- Layar 4: bicara (satu layar: tab A/B, pindah room, dok, panel pengaturan) ----------

    private var slotB = false
    private var titleView: TextView? = null
    private var tabA: TextView? = null
    private var tabB: TextView? = null
    private var dotA: View? = null
    private var dotB: View? = null
    private var handsBadge: TextView? = null
    private var panelView: View? = null
    private var dockHands: Pair<LinearLayout, SketchDrawable>? = null
    private var dockSet: Pair<LinearLayout, SketchDrawable>? = null
    private var dockSwapLabel: TextView? = null
    private var handsBtns: List<TextView> = emptyList()
    private var sensBtns: List<TextView> = emptyList()
    private var sensBox: View? = null
    private var keyValue: TextView? = null
    private var xcoverValue: TextView? = null
    private var secondValue: TextView? = null

    private val ink = 0xFF1A0A2E.toInt()
    private val panelBg = 0xFF241238.toInt()
    private val chipLine = 0xFF4A2E66.toInt()

    private fun rounded(fill: Int, radiusDp: Float, stroke: Int = 0, strokeDp: Float = 0f) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(radiusDp)
        if (strokeDp > 0f) setStroke(dp(strokeDp).toInt().coerceAtLeast(1), stroke)
    }

    private fun chip(s: String, onClick: () -> Unit) = TextView(this).apply {
        text = s; gravity = Gravity.CENTER; maxLines = 1
        typeface = fontMonoBold; setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setPadding(dpi(14), 0, dpi(14), 0)
        isClickable = true; isFocusable = true
        setOnClickListener { onClick() }
    }

    /** Tombol dok bawah: ikon garis + tulisan kecil. */
    private fun dockButton(kind: String, label: String, seed: Int, onClick: () -> Unit): Triple<LinearLayout, SketchDrawable, TextView> {
        val icon = SketchDrawable(kind, white, null, dp(2.2f), seed, 0f)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = rounded(panelBg, 18f)
            isClickable = true; isFocusable = true
            contentDescription = label
            setOnClickListener { onClick() }
        }
        box.addView(View(this).apply { background = icon }, LinearLayout.LayoutParams(dpi(22), dpi(22)))
        val t = text(label, 11f, white, fontMonoBold).apply { gravity = Gravity.CENTER; maxLines = 1 }
        box.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(4) })
        return Triple(box, icon, t)
    }

    /** Baris pengaturan: nama di kiri, nilai di kanan. */
    private fun settingRow(name: String, value: String, valueColor: Int, onClick: () -> Unit): Pair<View, TextView> {
        val v = text(value, 13f, valueColor, fontMonoBold).apply { gravity = Gravity.END; maxLines = 1 }
        val r = row(
            text(name, 14f, white, fontMono).apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) },
            v
        ).apply {
            minimumHeight = dpi(48)
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }
        return r to v
    }

    private fun segmented(labels: List<String>, onPick: (Int) -> Unit): Pair<LinearLayout, List<TextView>> {
        val box = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btns = labels.mapIndexed { i, l ->
            chip(l) { onPick(i) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f) }.also {
                box.addView(it, LinearLayout.LayoutParams(0, dpi(44), 1f).apply { if (i > 0) leftMargin = dpi(6) })
            }
        }
        return box to btns
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showTalk() {
        val code = PttPrefs.code(prefs)
        PttPrefs.rememberRoom(prefs, code)
        val second = PttPrefs.second(prefs)
        slotB = prefs.getBoolean(PttPrefs.KEY_SLOT_B, false) && second.isNotEmpty()

        val root = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF130720.toInt(), 0xFF2C0E47.toInt(), 0xFF7A1C5E.toInt(), 0xFF3A1048.toInt(), 0xFF170820.toInt()))
        }
        window.statusBarColor = 0xFF130720.toInt()
        window.navigationBarColor = 0xFF170820.toInt()
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(16), dpi(14), dpi(16), dpi(12))
        }
        root.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Kepala: nama room (ketuk = ganti nama) · online · kode, lalu jeda dan undang
        val title = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setOnClickListener { askRoomName(activeCode()) { showTalk() } }
        }
        val tv = text(PttPrefs.roomLabel(prefs, code).uppercase(), 24f, peachInk, fontDoto).apply {
            if (Build.VERSION.SDK_INT >= 26) fontVariationSettings = "'wght' 900"
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(dp(12f), 0f, 0f, 0xDDFF3D8B.toInt())
        }
        title.addView(tv); titleView = tv
        val online = body("Menghubungkan…", peachInk).apply { maxLines = 1 }
        title.addView(online); onlineView = online
        val pp = FrameLayout(this)
        val pauseIc = iconButton("pause", "Jeda room", 57) { togglePause() }
        val playIc = iconButton("play", "Lanjutkan room", 59) { togglePause() }
        pp.addView(pauseIc, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pp.addView(playIc, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pauseIcon = pauseIc; playIcon = playIc
        col.add(row(
            title.also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) },
            sized(pp, 48, 48),
            sized(iconButton("people", "Undang anggota", 44) { showRoom() }, 48, 48).also {
                (it.layoutParams as LinearLayout.LayoutParams).leftMargin = dpi(8)
            }
        ))

        // Pita kuning saat room dijeda
        val banner = text("⏸  ROOM DIJEDA · KETUK UNTUK LANJUT", 12f, 0xFF1A1600.toInt(), fontMonoBold).apply {
            gravity = Gravity.CENTER
            setPadding(dpi(14), dpi(10), dpi(14), dpi(10))
            background = rounded(pausedYellow, 14f)
            isClickable = true
            setOnClickListener { togglePause() }
            visibility = View.GONE
        }
        pausedBanner = banner
        col.add(banner, topDp = 10)

        // Tab A / B (juga bisa digeser di area tombol bicara)
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(0xFF1C0D2E.toInt(), 18f)
            setPadding(dpi(5), dpi(5), dpi(5), dpi(5))
        }
        val ta = chip("") { selectSlot(false) }.apply { gravity = Gravity.CENTER_VERTICAL; ellipsize = android.text.TextUtils.TruncateAt.END }
        val tb = chip("") { selectSlot(true) }.apply { gravity = Gravity.CENTER_VERTICAL; ellipsize = android.text.TextUtils.TruncateAt.END }
        tb.setOnLongClickListener { pickSecond(); true }
        tabs.addView(ta, LinearLayout.LayoutParams(0, dpi(44), 1f))
        tabs.addView(tb, LinearLayout.LayoutParams(0, dpi(44), 1f).apply { leftMargin = dpi(6) })
        tabA = ta; tabB = tb
        col.add(tabs, topDp = 12)

        // Pindah room langsung di layar ini: ketuk = masuk, tahan = jadikan tombol B
        col.add(row(
            label("Pindah room").apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) },
            text("tahan = jadikan tombol B", 11f, muted, fontMono)
        ), topDp = 12)
        val strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val saved = (listOf(code) + PttPrefs.rooms(prefs)).distinct()
        saved.forEach { c ->
            val isA = c == code
            val isB = c == second
            val ch = chip((if (isA) "A · " else if (isB) "B · " else "") + PttPrefs.roomLabel(prefs, c)) {
                when {
                    isA -> selectSlot(false)
                    isB -> { PttPrefs.setSecond(prefs, code); PttService.refreshSecond(); PttWidget.refresh(this); switchTo(c) } // tukar A ↔ B
                    else -> switchTo(c)
                }
            }
            ch.setTextColor(if (isA) ink else white)
            ch.background = when {
                isA -> rounded(orange, 20f)
                isB -> rounded(panelBg, 20f, neonCyan, 1.5f)
                else -> rounded(panelBg, 20f, chipLine, 1.5f)
            }
            if (!isA) ch.setOnLongClickListener { setSecondRoom(c); true }
            strip.addView(ch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dpi(40)).apply { rightMargin = dpi(8) })
        }
        strip.addView(chip("+ Gabung / buat") { addRoomMenu() }.apply {
            setTextColor(white)
            background = GradientDrawable().apply { cornerRadius = dp(20f); setStroke(dpi(1).coerceAtLeast(2), muted, dp(5f), dp(4f)) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dpi(40)))
        col.add(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(strip) }, topDp = 8)

        // Anggota room yang sedang dipilih
        val members = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        col.add(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            background = rounded(0xB31C0D2E.toInt(), 18f)
            setPadding(dpi(10), dpi(8), dpi(10), dpi(8))
            addView(members)
        }, topDp = 12)
        membersBox = members

        // Area bicara: status, tombol, titik A/B. Geser kiri/kanan = pindah A ↔ B.
        val area = FrameLayout(this)
        val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val status = text("SIAP_", 26f, white, fontDoto).apply {
            if (Build.VERSION.SDK_INT >= 26) fontVariationSettings = "'wght' 900"
            gravity = Gravity.CENTER; maxLines = 1
        }
        top.addView(status); statusView = status
        val badge = text("", 11f, 0xFF2A1600.toInt(), fontMonoBold).apply {
            gravity = Gravity.CENTER
            setPadding(dpi(12), dpi(5), dpi(12), dpi(5))
            background = rounded(0xFFFFD23F.toInt(), 12f)
            visibility = View.GONE
        }
        top.addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(6) })
        handsBadge = badge
        area.addView(top, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply { topMargin = dpi(6) })

        val talk = TalkButtonView(this, false, resources.displayMetrics.density)
        var resumeTap = false
        var downX = 0f
        var swiped = false
        // Tunda sebentar sebelum minta giliran, supaya geser A ↔ B tidak sempat mengirim suara
        val startTalk = Runnable { if (!swiped && talk.held) pressSlot() }
        talk.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; swiped = false
                    if (talk.paused) { resumeTap = true; togglePause() }
                    else { v.isPressed = true; talk.held = true; v.postDelayed(startTalk, 90L) }
                }
                MotionEvent.ACTION_MOVE -> if (!resumeTap && !swiped && kotlin.math.abs(e.rawX - downX) > dp(70f)) {
                    swiped = true
                    v.removeCallbacks(startTalk)
                    v.isPressed = false; talk.held = false; PttService.releaseTalk()
                    selectSlot(!slotB)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(startTalk)
                    if (resumeTap) resumeTap = false
                    else if (!swiped) { v.isPressed = false; talk.held = false; PttService.releaseTalk() }
                }
            }
            true
        }
        talkView = talk
        area.addView(talk, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER).apply {
            topMargin = dpi(64); bottomMargin = dpi(44)
        })
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val dots = row(gravity = Gravity.CENTER)
        val da = View(this); val db = View(this)
        dots.addView(da, LinearLayout.LayoutParams(dpi(22), dpi(6)))
        dots.addView(db, LinearLayout.LayoutParams(dpi(6), dpi(6)).apply { leftMargin = dpi(6) })
        dotA = da; dotB = db
        bottom.addView(dots)
        val hint = body("Tahan lingkaran untuk bicara · geser untuk room lain", muted).apply { gravity = Gravity.CENTER; maxLines = 2 }
        bottom.addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(8) })
        hintView = hint
        area.addView(bottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        var areaX = 0f
        area.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { areaX = e.rawX }
                MotionEvent.ACTION_UP -> { if (kotlin.math.abs(e.rawX - areaX) > dp(60f)) selectSlot(!slotB) }
            }
            true
        }
        col.addView(area, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dpi(8) })

        // Dok bawah: semua pengaturan tanpa pindah layar
        val dock = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val dHands = dockButton("mic", "Bebas tangan", 71) { openPanel(true) }
        val dSwap = dockButton("swap", "Room B", 73) { selectSlot(!slotB) }
        val dQr = dockButton("qr", "QR & kode", 75) { showRoom() }
        val dSet = dockButton("sliders", "Pengaturan", 77) { openPanel(panelView?.visibility != View.VISIBLE) }
        listOf(dHands, dSwap, dQr, dSet).forEachIndexed { i, d ->
            dock.addView(d.first, LinearLayout.LayoutParams(0, dpi(60), 1f).apply { if (i > 0) leftMargin = dpi(8) })
        }
        dockHands = dHands.first to dHands.second
        dockSet = dSet.first to dSet.second
        dockSwapLabel = dSwap.third
        col.add(dock, topDp = 8)

        // Panel pengaturan: muncul di atas dok, di layar yang sama
        val panel = buildPanel(code)
        root.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            leftMargin = dpi(10); rightMargin = dpi(10); bottomMargin = dpi(12 + 60 + 10); topMargin = dpi(60)
        })
        panel.visibility = View.GONE
        panelView = panel

        show("talk", root)
        renderControls()
        render(PttService.state.value)
        maybeAskShareLoc()
        if (!paused()) ensureConnected()
    }

    private fun buildPanel(code: String): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(16), dpi(10), dpi(16), dpi(12))
        }
        box.add(row(
            text("Pengaturan", 15f, white, fontMonoBold).apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) },
            chip("Tutup") { openPanel(false) }.apply { setTextColor(muted); minHeight = dpi(44) }
        ))
        box.add(label("Bebas tangan di HP ini"), topDp = 4)
        val (hb, hbtns) = segmented(listOf("Mati", "Balas otomatis", "VOX")) { i ->
            if (i == PttPrefs.HANDS_OFF) setHands(PttPrefs.HANDS_OFF)
            else if (i != PttPrefs.hands(prefs)) confirmHands(i)
        }
        handsBtns = hbtns
        box.add(hb, topDp = 6)
        val sens = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sens.add(label("Kepekaan suara"))
        val (sb, sbtns) = segmented(listOf("Rendah", "Sedang", "Tinggi")) { i ->
            prefs.edit().putInt(PttPrefs.KEY_VOX_SENS, i).apply()
            PttService.refreshHands()
            renderControls()
        }
        sensBtns = sbtns
        sens.add(sb, topDp = 6)
        sensBox = sens
        box.add(sens, topDp = 10)

        val (keyRow, kv) = settingRow("Tombol PTT fisik", "", neonCyan) { learnKey() }
        keyValue = kv
        box.add(keyRow, topDp = 6)
        val (xRow, xv) = settingRow("Tombol XCover (Samsung)", "", neonCyan) { toggleXcover() }
        xcoverValue = xv
        box.add(xRow)
        val (bRow, bv) = settingRow("Tombol B di widget", "", neonCyan) { pickSecond() }
        secondValue = bv
        box.add(bRow)
        box.add(settingRow("Ganti nama room", PttPrefs.roomLabel(prefs, code), muted) { askRoomName(activeCode()) { showTalk() } }.first)
        box.add(settingRow("Lokasi saat bicara",
            if (!PttPrefs.MAP_ON) "nonaktif sementara" else if (PttPrefs.shareLoc(prefs, code)) "NYALA" else "MATI", muted) {
            if (PttPrefs.MAP_ON) { toggleShareLoc(); showTalk() } else toast("Peta & lokasi dinonaktifkan sementara")
        }.first)
        box.add(settingRow("Keluar dari room", "simpan / hapus", 0xFFFF6B9E.toInt()) { leaveMenu() }.first)
        box.add(updateLink())
        return ScrollView(this).apply {
            background = rounded(panelBg, 24f, 0x66FF3D8B, 1.5f)
            elevation = dp(16f)
            isFillViewport = false
            addView(box)
        }
    }

    private fun openPanel(open: Boolean) {
        panelView?.visibility = if (open) View.VISIBLE else View.GONE
        renderControls()
    }

    /** Kode room yang sedang dipilih di layar (A = room utama, B = room kedua). */
    private fun activeCode(): String = if (slotB) PttPrefs.second(prefs).ifEmpty { PttPrefs.code(prefs) } else PttPrefs.code(prefs)

    private fun selectSlot(b: Boolean) {
        if (b && PttPrefs.second(prefs).isEmpty()) { pickSecond(); return }
        if (b == slotB) return
        talkView?.held = false
        PttService.releaseTalk()
        slotB = b
        prefs.edit().putBoolean(PttPrefs.KEY_SLOT_B, b).apply()
        lastMembers = null
        talkView?.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        renderControls()
        render(PttService.state.value)
    }

    /** Bicara ke room yang sedang dipilih di layar. */
    private fun pressSlot() {
        if (!PttService.state.value.connected) { ensureConnected(); return }
        if (slotB) PttService.pressTalkSecond() else PttService.pressTalk()
    }

    private fun setSecondRoom(c: String) {
        PttPrefs.setSecond(prefs, c)
        PttService.refreshSecond()
        PttWidget.refresh(this)
        toast("Tombol B: ${PttPrefs.roomLabel(prefs, c)}")
        showTalk()
    }

    private fun addRoomMenu() {
        AlertDialog.Builder(this)
            .setTitle("Tambah room")
            .setItems(arrayOf("Gabung pakai kode / QR", "Buat room baru")) { _, which ->
                if (which == 0) { PttService.disconnect(this); prefs.edit().remove(PttPrefs.KEY_CODE).apply(); showJoin() }
                else createRoom()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun leaveMenu() {
        AlertDialog.Builder(this)
            .setTitle("Keluar dari ${PttPrefs.roomLabel(prefs, PttPrefs.code(prefs))}?")
            .setItems(arrayOf("Keluar (room tetap di daftar)", "Keluar & hapus room ini dari daftar")) { _, which ->
                leaveRoom(forget = which == 1)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    // ---------- Tombol PTT fisik ----------

    private fun keyName(k: Int): String = when (k) {
        0 -> "belum ada"
        PttPrefs.KEYCODE_XCOVER -> "XCover"
        else -> KeyEvent.keyCodeToString(k).removePrefix("KEYCODE_").replace('_', ' ').lowercase()
    }

    /** Tekan tombol fisik apa saja (mis. tombol samping khusus HP rugged) untuk dijadikan tombol bicara. */
    private fun learnKey() {
        val msg = body("Tekan sekarang tombol fisik yang ingin dipakai untuk bicara, misalnya tombol samping khusus di HP rugged.\n\n" +
            "Tombol volume bawah tetap bisa dipakai. Tombol ini berfungsi saat Raka PTT terbuka; untuk tombol XCover Samsung saat layar mati, nyalakan \"Tombol XCover\".", white)
        val wrap = FrameLayout(this).apply { setPadding(dpi(24), dpi(12), dpi(24), 0); addView(msg) }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Atur tombol PTT")
            .setView(wrap)
            .setNeutralButton("Hapus tombol") { _, _ -> prefs.edit().remove(PttPrefs.KEY_PTT_KEY).apply(); renderControls() }
            .setNegativeButton("Batal", null)
            .create()
        dlg.setOnKeyListener { d, k, e ->
            if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_HOME || k == KeyEvent.KEYCODE_POWER) return@setOnKeyListener false
            if (e.action == KeyEvent.ACTION_UP) {
                prefs.edit().putInt(PttPrefs.KEY_PTT_KEY, k).apply()
                d.dismiss()
                toast("Tombol PTT: ${keyName(k)}")
                renderControls()
            }
            true
        }
        dlg.show()
    }

    private fun toggleXcover() {
        val on = prefs.getBoolean(PttPrefs.KEY_XCOVER, false)
        if (on) {
            prefs.edit().putBoolean(PttPrefs.KEY_XCOVER, false).apply()
            toast("Tombol XCover dimatikan")
            renderControls()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Pakai tombol XCover?")
            .setMessage("Untuk HP Samsung XCover: tombol XCover/PTT di samping jadi tombol bicara, juga saat layar mati. " +
                "Tekan dan tahan = bicara, lepas = selesai. Tetap ada bunyi bip dan tanda ON AIR.\n\n" +
                "Di HP, buka Pengaturan › Fitur lanjutan › Tombol XCover, lalu pilih Raka PTT bila diminta.")
            .setPositiveButton("Nyalakan") { _, _ ->
                prefs.edit().putBoolean(PttPrefs.KEY_XCOVER, true).apply()
                renderControls()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    /** Warna dan tulisan dok, panel, tab yang tidak bergantung pada status koneksi. */
    private fun renderControls() {
        val hands = PttPrefs.hands(prefs)
        val panelOpen = panelView?.visibility == View.VISIBLE
        dockHands?.let { (box, icon) ->
            val on = hands != PttPrefs.HANDS_OFF
            box.background = rounded(if (on) 0xFFFFD23F.toInt() else panelBg, 18f)
            icon.color = if (on) 0xFF2A1600.toInt() else white; icon.invalidateSelf()
            (box.getChildAt(1) as? TextView)?.apply {
                setTextColor(if (on) 0xFF2A1600.toInt() else white)
                text = when (hands) { PttPrefs.HANDS_VOX -> "VOX"; PttPrefs.HANDS_REPLY -> "Balas otomatis"; else -> "Bebas tangan" }
            }
        }
        dockSet?.let { (box, icon) ->
            box.background = rounded(if (panelOpen) orange else panelBg, 18f)
            icon.color = if (panelOpen) ink else white; icon.invalidateSelf()
            (box.getChildAt(1) as? TextView)?.setTextColor(if (panelOpen) ink else white)
        }
        dockSwapLabel?.text = if (slotB) "Room A" else "Room B"
        handsBtns.forEachIndexed { i, b ->
            val on = i == hands
            b.setTextColor(if (on) 0xFF2A1600.toInt() else white)
            b.background = if (on) rounded(0xFFFFD23F.toInt(), 12f) else rounded(0xFF1C0D2E.toInt(), 12f, chipLine, 1.5f)
        }
        sensBox?.visibility = if (hands == PttPrefs.HANDS_OFF) View.GONE else View.VISIBLE
        val sens = PttPrefs.voxSens(prefs)
        sensBtns.forEachIndexed { i, b ->
            val on = i == sens
            b.setTextColor(if (on) ink else white)
            b.background = if (on) rounded(neonCyan, 12f) else rounded(0xFF1C0D2E.toInt(), 12f, chipLine, 1.5f)
        }
        keyValue?.text = "Volume bawah" + prefs.getInt(PttPrefs.KEY_PTT_KEY, 0).let { if (it != 0) " + ${keyName(it)}" else "  ·  atur" }
        xcoverValue?.text = if (prefs.getBoolean(PttPrefs.KEY_XCOVER, false)) "NYALA" else "MATI"
        val sec = PttPrefs.second(prefs)
        secondValue?.text = if (sec.isEmpty()) "pilih ⇄" else "${PttPrefs.roomLabel(prefs, sec)} ⇄"
        handsBadge?.let {
            it.visibility = if (hands == PttPrefs.HANDS_OFF) View.GONE else View.VISIBLE
            it.text = if (hands == PttPrefs.HANDS_VOX) "BEBAS TANGAN · VOX" else "BALAS OTOMATIS ±12 DETIK"
        }
    }

    private fun renderTabs(a: PttState, b: PttState) {
        val code = PttPrefs.code(prefs)
        val sec = PttPrefs.second(prefs)
        fun on(s: PttState) = if (s.connected) "  ${s.members.size} on" else ""
        tabA?.apply {
            text = "A  ${PttPrefs.roomLabel(prefs, code)}${on(a)}"
            setTextColor(if (!slotB) ink else peachInk)
            background = if (!slotB) rounded(orange, 14f) else null
        }
        tabB?.apply {
            text = if (sec.isEmpty()) "B  + pilih room" else "B  ${PttPrefs.roomLabel(prefs, sec)}${on(b)}"
            setTextColor(if (slotB) ink else peachInk)
            background = if (slotB) rounded(neonCyan, 14f) else null
        }
        dotA?.apply {
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply { width = dpi(if (!slotB) 22 else 6) }
            background = rounded(orange, 3f)
        }
        dotB?.apply {
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply { width = dpi(if (slotB) 22 else 6) }
            background = rounded(neonCyan, 3f)
        }
        talkView?.slotB = slotB
    }

    // ---------- Jeda room: koneksi dimatikan, kode room tetap tersimpan ----------

    private fun paused() = prefs.getBoolean(PttPrefs.KEY_PAUSED, false)

    private fun togglePause() {
        if (PttService.state.value.running) {
            prefs.edit().putBoolean(PttPrefs.KEY_PAUSED, true).apply()
            PttService.disconnect(this)
        } else {
            ensureConnected()
        }
        render(PttService.state.value)
    }

    private fun startTalkOrConnect() {
        if (PttService.state.value.connected) PttService.pressTalk() else ensureConnected()
    }

    private fun ensureConnected() {
        prefs.edit().putBoolean(PttPrefs.KEY_PAUSED, false).apply()
        val s = PttService.state.value
        if (s.running) return
        if (!PttPrefs.isServerValid(PttPrefs.server(prefs))) { askServer(); return }
        val need = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) PttService.connect(this) else askPermissions.launch(missing.toTypedArray())
        askBatteryOnce()
    }

    @SuppressLint("BatteryLife")
    private fun askBatteryOnce() {
        if (prefs.getBoolean("asked_battery", false)) return
        prefs.edit().putBoolean("asked_battery", true).apply()
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) { }
    }

    // ---------- Lokasi saat bicara ----------

    private fun toggleShareLoc() {
        val code = PttPrefs.code(prefs)
        if (PttPrefs.shareLoc(prefs, code)) {
            PttPrefs.setShareLoc(prefs, code, false)
            toast("Lokasi tidak lagi dibagikan di room ini")
        } else enableShareLoc()
        renderMap()
    }

    private fun enableShareLoc() {
        if (PttGeo.hasPermission(this)) {
            PttPrefs.setShareLoc(prefs, PttPrefs.code(prefs), true)
            toast("Lokasi dibagikan saat Anda bicara di room ini")
        } else {
            askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }

    /** Sekali saja: tawarkan berbagi lokasi saat bicara. */
    private fun maybeAskShareLoc() {
        if (!PttPrefs.MAP_ON) return
        // Izin sudah ada: lokasi otomatis ikut terkirim saat bicara (bisa dimatikan per room di menu)
        if (PttGeo.hasPermission(this)) return
        if (prefs.getBoolean(PttPrefs.KEY_LOC_ASKED, false)) return
        prefs.edit().putBoolean(PttPrefs.KEY_LOC_ASKED, true).apply()
        AlertDialog.Builder(this)
            .setTitle("Bagikan lokasi saat bicara?")
            .setMessage("Saat Anda menekan tombol bicara, posisi Anda ikut terkirim ke anggota room ini dan muncul di peta mereka. " +
                "Posisi hanya diambil saat Anda menekan tombol bicara, dibulatkan ±100 m (cukup untuk tahu desanya). Tidak dilacak terus-menerus. Bisa dimatikan kapan saja lewat menu room.")
            .setPositiveButton("Bagikan") { _, _ -> enableShareLoc() }
            .setNegativeButton("Nanti") { _, _ -> PttPrefs.setShareLoc(prefs, PttPrefs.code(prefs), false) }
            .show()
    }

    /** Posisi yang sedang disorot: yang bicara, atau yang terakhir mengirim lokasi. */
    private fun focusLoc(): Pair<String, PttGeo.Loc>? {
        val a = PttService.state.value
        val b = PttService.second.value
        val others = b.locs + a.locs
        val who = (a.talker ?: b.talker)?.takeIf { it in others } ?: others.maxByOrNull { it.value.ts }?.key ?: return null
        return who to others.getValue(who)
    }

    private fun openFocusMap() {
        val f = focusLoc()
        if (f == null) { toast("Belum ada lokasi anggota"); return }
        try { startActivity(PttGeo.mapIntent(f.first, f.second)) } catch (e: Exception) { toast("Tidak ada aplikasi peta") }
    }

    private fun renderMap() {
        val mv = mapView ?: return
        val v = MiniMap.version.value
        if (v != mapShownVersion) {
            val bmp = MiniMap.load(this)
            if (bmp != null) { mv.setImageBitmap(bmp); mapShownVersion = v }
        }
        val f = focusLoc()
        val sharing = PttPrefs.shareLoc(prefs, PttPrefs.code(prefs))
        val place = f?.let { PttGeo.place(this, it.second) { renderMap() } }
        mapInfo?.text = when {
            f != null -> (if (place != null) "📍 $place\n" else "") +
                "${f.first} · ${PttGeo.describe(PttGeo.me.value, f.second)}\n${PttGeo.coord(f.second)}  ·  ketuk untuk buka peta"
            sharing -> "Belum ada lokasi anggota. Lokasi Anda dibagikan saat bicara."
            else -> "Lokasi Anda tidak dibagikan. Nyalakan di menu room."
        }
        if (mapShownVersion < 0) {
            MiniMap.update(this, MiniMap.Snapshot(PttGeo.me.value, emptyMap(), null))
        }
    }

    private fun confirmLeave() {
        val code = PttPrefs.code(prefs)
        val items = arrayOf(
            "Pindah room",
            "Ganti nama room",
            "Room kedua di widget (tombol B)",
            if (!PttPrefs.MAP_ON) "Lokasi & peta: nonaktif sementara"
            else if (PttPrefs.shareLoc(prefs, code)) "Lokasi saat bicara: NYALA (ketuk = matikan)" else "Lokasi saat bicara: MATI (ketuk = nyalakan)",
            "Bebas tangan di HP ini: " + when (PttPrefs.hands(prefs)) {
                PttPrefs.HANDS_VOX -> "VOX (bicara saja)"
                PttPrefs.HANDS_REPLY -> "balas otomatis"
                else -> "MATI"
            },
            "Keluar dari room",
            "Keluar & hapus room ini dari daftar"
        )
        AlertDialog.Builder(this)
            .setTitle("${PttPrefs.roomLabel(prefs, code)} · ${PttPrefs.prettyCode(code)}")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> pickRoom(exclude = code)
                    1 -> askRoomName(code) { showTalk() }
                    2 -> pickSecond()
                    3 -> if (PttPrefs.MAP_ON) toggleShareLoc() else toast("Peta & lokasi dinonaktifkan sementara")
                    4 -> pickHands()
                    5 -> leaveRoom(forget = false)
                    6 -> leaveRoom(forget = true)
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    // ---------- Bebas tangan (hanya berlaku di HP ini, atas izin pemilik HP) ----------

    private fun pickHands() {
        val cur = PttPrefs.hands(prefs)
        val items = arrayOf(
            "Mati (tekan tombol untuk bicara)",
            "Balas otomatis: mikrofon siap ±12 detik setelah ada yang bicara",
            "VOX: selalu siap, cukup bicara tanpa menekan apa pun"
        )
        AlertDialog.Builder(this)
            .setTitle("Bebas tangan di HP ini")
            .setSingleChoiceItems(items, cur) { d, which ->
                d.dismiss()
                if (which == PttPrefs.HANDS_OFF) setHands(PttPrefs.HANDS_OFF)
                else confirmHands(which)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun confirmHands(mode: Int) {
        val room = PttPrefs.roomLabel(prefs, PttPrefs.code(prefs))
        val what = if (mode == PttPrefs.HANDS_VOX)
            "mikrofon HP ini terus mendengarkan dan otomatis mengirim suara ke room \"$room\" setiap ada orang bicara di dekatnya"
        else
            "setelah ada yang bicara di room \"$room\", mikrofon HP ini terbuka ±12 detik dan otomatis mengirim balasan bila ada suara"
        AlertDialog.Builder(this)
            .setTitle("Izinkan bebas tangan?")
            .setMessage("Dengan fitur ini, $what.\n\nSetiap kali suara terkirim ada bunyi bip dan tanda ON AIR di widget, " +
                "dan notifikasi menampilkan \"🎙\" selama fitur aktif. Hanya bisa dinyalakan/dimatikan dari HP ini.")
            .setPositiveButton("Izinkan") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("Kepekaan suara")
                    .setItems(arrayOf("Rendah (tempat ramai)", "Sedang", "Tinggi (suara pelan, mis. anak kecil)")) { _, sens ->
                        prefs.edit().putInt(PttPrefs.KEY_VOX_SENS, sens).apply()
                        setHands(mode)
                    }
                    .show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun setHands(mode: Int) {
        prefs.edit().putInt(PttPrefs.KEY_HANDS, mode).apply()
        PttService.refreshHands()
        PttWidget.refresh(this)
        renderControls()
        toast(when (mode) {
            PttPrefs.HANDS_VOX -> "Bebas tangan (VOX) aktif di HP ini"
            PttPrefs.HANDS_REPLY -> "Balas otomatis aktif di HP ini"
            else -> "Bebas tangan dimatikan"
        })
    }

    /** Keluar ke layar awal. Room tetap ada di daftar tersimpan kecuali forget = true. */
    private fun leaveRoom(forget: Boolean) {
        val code = PttPrefs.code(prefs)
        PttService.disconnect(this)
        if (forget) PttPrefs.forgetRoom(prefs, code)
        prefs.edit().remove(PttPrefs.KEY_CODE).putBoolean(PttPrefs.KEY_PAUSED, false).apply()
        showStart()
    }

    /** Daftar room tersimpan + gabung kode baru + buat room baru. */
    private fun pickRoom(exclude: String = "") {
        val saved = PttPrefs.rooms(prefs).filter { it != exclude }
        val labels = saved.map { "${PttPrefs.roomLabel(prefs, it)}  ·  ${PttPrefs.prettyCode(it)}" } + listOf("Gabung pakai kode lain", "Buat room baru")
        AlertDialog.Builder(this)
            .setTitle(if (saved.isEmpty()) "Pindah room" else "Pilih room")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < saved.size -> switchTo(saved[which])
                    which == saved.size -> { PttService.disconnect(this); prefs.edit().remove(PttPrefs.KEY_CODE).apply(); showJoin() }
                    else -> createRoom()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    /** Pilih room kedua untuk tombol B di widget: didengar bersamaan, bicara tanpa pindah room. */
    private fun pickSecond() {
        val cur = PttPrefs.code(prefs)
        val chosen = PttPrefs.second(prefs)
        val options = PttPrefs.rooms(prefs).filter { it != cur }
        if (options.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Room kedua di widget")
                .setMessage("Belum ada room lain yang tersimpan. Masuk dulu ke room lain sekali (lewat kode, QR, atau link undangan), lalu pilih di sini.")
                .setPositiveButton("Oke", null)
                .show()
            return
        }
        val labels = options.map { (if (it == chosen) "✓ " else "") + "${PttPrefs.roomLabel(prefs, it)}  ·  ${PttPrefs.prettyCode(it)}" } +
            listOf("Tidak pakai room kedua")
        AlertDialog.Builder(this)
            .setTitle("Tombol B di widget")
            .setItems(labels.toTypedArray()) { _, which ->
                PttPrefs.setSecond(prefs, if (which < options.size) options[which] else "")
                PttService.refreshSecond()
                PttWidget.refresh(this)
                renderSecond(PttService.second.value)
                toast(if (which < options.size) "Tombol B: ${PttPrefs.roomLabel(prefs, options[which])}" else "Room kedua dimatikan")
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun renderSecond(s: PttState) {
        if (screen == "talk") { render(PttService.state.value); return }
        val v = secondView ?: return
        val code = PttPrefs.second(prefs)
        v.text = if (code.isEmpty()) "+ Tambah room kedua untuk widget (tombol B)" else {
            val name = PttPrefs.roomLabel(prefs, code)
            val st = when {
                s.talker != null -> "${s.talker} bicara"
                s.meTalking -> "Anda bicara"
                s.connected -> "${s.members.size} online"
                s.running -> "menyambung…"
                else -> "offline"
            }
            "Tombol B: $name · $st  ⇄"
        }
    }

    /** Putus dari room sekarang, tunggu layanan berhenti, lalu masuk ke room lain. */
    private fun switchTo(code: String) {
        PttService.disconnect(this)
        prefs.edit().putString(PttPrefs.KEY_CODE, code).putBoolean(PttPrefs.KEY_PAUSED, false).apply()
        toast("Pindah ke ${PttPrefs.roomLabel(prefs, code)}…")
        lifecycleScope.launch {
            withTimeoutOrNull(4000L) { PttService.state.first { !it.running } }
            showTalk()
        }
    }

    private fun render(s: PttState) {
        if (screen != "talk") return
        val b = PttService.second.value
        if (slotB && PttPrefs.second(prefs).isEmpty()) slotB = false
        val v = if (slotB) b else s   // room yang sedang dipilih di layar
        renderTabs(s, b)
        titleView?.text = PttPrefs.roomLabel(prefs, activeCode()).uppercase()
        talkView?.talking = v.meTalking
        talkView?.listening = v.talker != null
        val isPaused = !s.running && paused()
        pauseIcon?.visibility = if (s.running) View.VISIBLE else View.GONE
        playIcon?.visibility = if (s.running) View.GONE else View.VISIBLE
        talkView?.paused = isPaused
        pausedBanner?.visibility = if (isPaused) View.VISIBLE else View.GONE
        if (pausedLook != isPaused) {
            pausedLook = isPaused
            playIcon?.background = iconBg("play", 59, if (isPaused) pausedYellow else null)
        }
        statusView?.setTextColor(if (isPaused) 0xFFFFD60A.toInt() else if (doodle) Color.WHITE else white)
        onlineView?.setTextColor(if (isPaused) 0xFFFFD60A.toInt() else if (doodle) 0xFF2ECC71.toInt() else peachInk)
        hintView?.text = if (isPaused) "Room dijeda, kode tetap tersimpan. Ketuk lingkaran atau ▶ untuk lanjut."
            else "Tahan lingkaran atau tombol volume bawah · geser untuk room lain"
        onlineView?.text = when {
            s.connected -> "${v.members.size} online · ${PttPrefs.prettyCode(activeCode())}"
            s.running -> "Menghubungkan…"
            isPaused -> "⏸ Room dijeda"
            else -> "Belum terhubung, ketuk lingkaran"
        }
        val msg = when {
            v.meTalking -> if (doodle) "Anda sedang bicara…" else "ON AIR..."
            v.waiting -> if (doodle) "Meminta giliran…" else "TUNGGU..."
            v.talker != null -> if (doodle) "${v.talker} sedang bicara" else "${v.talker} BICARA".uppercase()
            s.message != null && !s.connected -> s.message
            s.connected -> if (doodle) "Siap bicara" else "SIAP_"
            isPaused -> if (doodle) "Dijeda" else "JEDA"
            else -> if (doodle) "Belum terhubung" else "OFFLINE"
        }
        statusView?.text = msg
        renderMap()
        if (v.members != lastMembers || v.talker != lastTalker || v.meTalking != lastMeTalking) {
            lastMembers = v.members; lastTalker = v.talker; lastMeTalking = v.meTalking
            renderMembers(v)
        }
    }

    private fun renderMembers(s: PttState) {
        val box = membersBox ?: return
        box.removeAllViews()
        val me = PttPrefs.name(prefs)
        val names = s.members.ifEmpty { listOf(me) }
        names.forEachIndexed { i, n ->
            val active = (n == s.talker) || (n == me && s.meTalking)
            val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            val initial = n.trim().take(1).uppercase().ifEmpty { "?" }
            val avatar = FrameLayout(this)
            if (doodle) {
                avatar.background = SketchDrawable("circle", if (active) 0xFFFF9F1C.toInt() else 0xFF4A4A4A.toInt(), null, dp(if (active) 3f else 1.6f), 50 + i)
                avatar.addView(DoodleTextView(this).apply { text = initial; sizePx = dp(24f); single = Doodle.PALETTE[i % Doodle.PALETTE.size] },
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            } else {
                avatar.background = if (active) GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(dpi(3), orange) }
                    else DotRingDrawable(0xFF7A3FA0.toInt(), dp(3f), dp(6f))
                avatar.addView(text(initial, 17f, if (active) orange else white, fontDoto).apply {
                    if (Build.VERSION.SDK_INT >= 26) fontVariationSettings = "'wght' 900"
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            }
            cell.addView(avatar, LinearLayout.LayoutParams(dpi(42), dpi(42)))
            cell.addView((if (doodle) text(n, 16f, if (active) 0xFFFF9F1C.toInt() else 0xFFBDBDBD.toInt(), fontHand)
                else text(n, 11f, if (active) orange else muted, fontMono)).apply { maxLines = 1; gravity = Gravity.CENTER })
            box.addView(cell, LinearLayout.LayoutParams(dpi(68), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    // ---------- Buat room ----------

    private fun createRoom(key: String = "") {
        val srv = PttPrefs.server(prefs)
        if (!PttPrefs.isServerValid(srv)) { askServer { createRoom() }; return }
        toast("Membuat room…")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val body = JSONObject().put("key", key).toString().toRequestBody("application/json".toMediaType())
                    val req = Request.Builder().url(PttPrefs.httpBase(srv) + "/family").post(body).build()
                    http.newCall(req).execute().use { res ->
                        val json = JSONObject(res.body?.string().orEmpty().ifEmpty { "{}" })
                        when {
                            res.isSuccessful -> Result.success(json.getString("code"))
                            res.code == 403 -> Result.failure(SecurityException(json.optString("error")))
                            else -> Result.failure(Exception(json.optString("error", "HTTP ${res.code}")))
                        }
                    }
                } catch (e: Exception) { Result.failure(e) }
            }
            result.onSuccess { code ->
                PttService.disconnect(this@MainActivity)
                val c = PttPrefs.normalizeCode(code)
                prefs.edit().putString(PttPrefs.KEY_CODE, c).apply()
                showRoom()
                askRoomName(c) { showRoom() }
            }.onFailure { e ->
                if (e is SecurityException) askText("Kunci pembuat", "Server ini meminta kunci untuk membuat room.", "") { createRoom(it) }
                else toast("Gagal membuat room: ${e.message ?: "periksa internet"}")
            }
        }
    }

    // ---------- Pengaturan server (tersembunyi: tekan lama judul) ----------

    private fun askServer(then: (() -> Unit)? = null) {
        askText("Alamat server", "Alamat server room keluarga (wss://…). Sama untuk semua anggota.", PttPrefs.server(prefs)) { v ->
            if (!PttPrefs.isServerValid(v)) { toast("Alamat harus diawali wss://"); return@askText }
            prefs.edit().putString(PttPrefs.KEY_SERVER, v.trim()).apply()
            then?.invoke()
        }
    }

    /** Beri / ganti nama room. Nama hanya untuk memudahkan, kode undangan tidak berubah. */
    private fun askRoomName(code: String, then: () -> Unit) {
        val field = EditText(this).apply {
            setText(PttPrefs.roomName(prefs, code))
            hint = "Contoh: Keluarga Raka, Liburan Bali"
            setSingleLine()
            filters = arrayOf(InputFilter.LengthFilter(PttPrefs.ROOM_NAME_MAX))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setSelection(text.length)
        }
        val wrap = FrameLayout(this).apply { setPadding(dpi(20), dpi(8), dpi(20), 0); addView(field) }
        AlertDialog.Builder(this)
            .setTitle("Nama room")
            .setMessage("Kode ${PttPrefs.prettyCode(code)}. Nama ini ikut terkirim di link undangan.")
            .setView(wrap)
            .setPositiveButton("Simpan") { _, _ ->
                PttPrefs.setRoomName(prefs, code, field.text.toString())
                PttWidget.refresh(this)
                then()
            }
            .setNegativeButton("Nanti", null)
            .show()
    }

    private fun askText(title: String, message: String, value: String, onOk: (String) -> Unit) {
        val field = EditText(this).apply { setText(value); setSingleLine() }
        val wrap = FrameLayout(this).apply { setPadding(dpi(20), dpi(8), dpi(20), 0); addView(field) }
        AlertDialog.Builder(this)
            .setTitle(title).setMessage(message).setView(wrap)
            .setPositiveButton("Simpan") { _, _ -> onOk(field.text.toString().trim()) }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
