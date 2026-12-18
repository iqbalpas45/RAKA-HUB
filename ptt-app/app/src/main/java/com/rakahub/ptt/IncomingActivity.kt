package com.rakahub.ptt

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

/**
 * Layar "panggilan masuk" PTT: muncul saat anggota keluarga bicara, juga di atas layar kunci.
 * Nama yang bicara tampil besar, dan tombol PTT ada di tengah untuk langsung membalas (tahan untuk bicara).
 * Menutup sendiri setelah 45 detik tanpa percakapan.
 */
class IncomingActivity : ComponentActivity() {

    companion object {
        const val EXTRA_TALKER = "talker"
        /** true = panggilan dari room kedua (tombol B), balasan dikirim ke room itu. */
        const val EXTRA_SECOND = "second"
        private const val IDLE_CLOSE_MS = 45_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val closeIdle = Runnable { finish() }
    private lateinit var nameView: TextView
    private lateinit var statusView: TextView
    private lateinit var talk: TalkButtonView
    private var lastTalker: String? = null
    private var second = false
    private lateinit var roomView: TextView
    private lateinit var locView: TextView
    private lateinit var mapView: android.widget.ImageView
    private var mapShown = -1
    private var collectJob: kotlinx.coroutines.Job? = null
    private val roomFlow get() = if (second) PttService.second else PttService.state
    private var doodle = false

    private val dp get() = resources.displayMetrics.density
    private fun dpi(v: Int) = (v * dp).toInt()

    private val hand: Typeface by lazy {
        Typeface.create("sans-serif-condensed", Typeface.BOLD_ITALIC)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = 0xFF120624.toInt()
        window.navigationBarColor = 0xFF140820.toInt()
        lastTalker = intent?.getStringExtra(EXTRA_TALKER)
        second = intent?.getBooleanExtra(EXTRA_SECOND, false) == true

        val root = FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF120624.toInt(), 0xFF35104F.toInt(), 0xFF7E1C68.toInt(), 0xFFB8336A.toInt(), 0xFF3A0F4D.toInt(), 0xFF140820.toInt()))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dpi(24), dpi(48), dpi(24), dpi(32))
        }
        root.addView(col, FrameLayout.LayoutParams(-1, -1))

        col.addView(TextView(this).apply {
            text = "PANGGILAN PTT"
            typeface = hand
            setTextColor(0xFFFFE3F1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            letterSpacing = 0.04f
            gravity = Gravity.CENTER
            setShadowLayer(12 * dp, 0f, 0f, 0xDDFF3D8B.toInt())
        }, LinearLayout.LayoutParams(-1, -2))
        roomView = TextView(this).apply {
            typeface = hand
            setTextColor(0xFFFF8A3D.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            maxLines = 1
        }
        col.addView(roomView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(6) })

        nameView = TextView(this).apply {
            typeface = hand
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 46f)
            gravity = Gravity.CENTER
            maxLines = 1
            text = lastTalker ?: "Keluarga"
        }
        col.addView(nameView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(18) })

        statusView = TextView(this).apply {
            typeface = hand
            setTextColor(0xFF3EF0E8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
        }
        col.addView(statusView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(4) })

        // Posisi yang bicara (bila dibagikan): jarak/arah + minimap kecil, ketuk = buka peta
        locView = TextView(this).apply {
            setTextColor(0xFFFFE08A.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setOnClickListener { openMap() }
        }
        col.addView(locView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(6) })
        mapView = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            contentDescription = "Peta posisi yang bicara"
            visibility = View.GONE
            setOnClickListener { openMap() }
        }
        col.addView(mapView, LinearLayout.LayoutParams(-1, dpi(130)).apply { topMargin = dpi(6) })

        col.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        talk = TalkButtonView(this, doodle, dp)
        talk.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true; talk.held = true
                    handler.removeCallbacks(closeIdle)
                    if (second) PttService.pressTalkSecond() else PttService.pressTalk()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false; talk.held = false
                    PttService.releaseTalk()
                }
            }
            true
        }
        val holder = FrameLayout(this)
        holder.addView(talk, FrameLayout.LayoutParams(dpi(240), dpi(240), Gravity.CENTER))
        col.addView(holder, LinearLayout.LayoutParams(-1, dpi(250)))
        col.addView(TextView(this).apply {
            typeface = hand
            setTextColor(0xFFC9A6D9.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            text = "Tahan lingkaran untuk membalas"
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(6) })
        col.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        buttons.addView(pill("Tutup", 0xFFFF3D8B.toInt()) { finish() }, LinearLayout.LayoutParams(0, dpi(58), 1f))
        buttons.addView(View(this), LinearLayout.LayoutParams(dpi(16), 1))
        buttons.addView(pill("Buka aplikasi", 0xFF3EF0E8.toInt()) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
        }, LinearLayout.LayoutParams(0, dpi(58), 1f))
        col.addView(buttons, LinearLayout.LayoutParams(-1, -2))

        setContentView(root)
        IncomingAlert.cancel(this)

        watch()
    }

    /** Ikuti keadaan room yang memanggil (room utama atau room kedua). */
    private fun watch() {
        collectJob?.cancel()
        roomView.text = PttPrefs.roomLabel(PttPrefs.get(this), roomFlow.value.code)
        collectJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                roomFlow.collect { render(it) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                MiniMap.version.collect { renderLoc(roomFlow.value) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_TALKER)?.let { lastTalker = it; nameView.text = it }
        val s2 = intent.getBooleanExtra(EXTRA_SECOND, false)
        if (s2 != second && !talk.held) { second = s2; watch() }
        IncomingAlert.cancel(this)
    }

    override fun onDestroy() {
        handler.removeCallbacks(closeIdle)
        if (talk.held) PttService.releaseTalk()
        super.onDestroy()
    }

    private fun render(s: PttState) {
        if (!s.running) { finish(); return }
        if (s.code.isNotEmpty()) roomView.text = PttPrefs.roomLabel(PttPrefs.get(this), s.code)
        if (s.talker != null) { lastTalker = s.talker; nameView.text = s.talker }
        talk.talking = s.meTalking
        talk.listening = s.talker != null
        val (msg, color) = when {
            !s.connected -> "Menyambung ulang…" to 0xFFC9A6D9.toInt()
            s.meTalking -> "Anda sedang bicara…" to 0xFFFF8A3D.toInt()
            s.waiting -> "Menunggu giliran…" to 0xFFFFD23F.toInt()
            s.talker != null -> "sedang bicara…" to 0xFF3EF0E8.toInt()
            else -> "Selesai bicara. Giliran Anda?" to 0xFF3EF0E8.toInt()
        }
        statusView.text = msg
        statusView.setTextColor(color)
        renderLoc(s)
        handler.removeCallbacks(closeIdle)
        if (s.talker == null && !s.meTalking && !s.waiting && !talk.held) handler.postDelayed(closeIdle, IDLE_CLOSE_MS)
    }

    private fun talkerLoc(s: PttState): PttGeo.Loc? = lastTalker?.let { s.locs[it] }

    private fun renderLoc(s: PttState) {
        val l = talkerLoc(s)
        if (l == null || !PttPrefs.MAP_ON) { locView.visibility = View.GONE; mapView.visibility = View.GONE; return }
        val place = PttGeo.place(this, l) { renderLoc(roomFlow.value) }
        locView.text = "📍 " + (if (place != null) "$place\n" else "") + PttGeo.describe(PttGeo.me.value, l)
        locView.visibility = View.VISIBLE
        val v = MiniMap.version.value
        if (v != mapShown) MiniMap.load(this)?.let { mapView.setImageBitmap(it); mapShown = v }
        mapView.visibility = if (mapShown >= 0) View.VISIBLE else View.GONE
    }

    private fun openMap() {
        val name = lastTalker ?: return
        val l = roomFlow.value.locs[name] ?: return
        try { startActivity(PttGeo.mapIntent(name, l)) } catch (e: Exception) { }
    }

    private fun pill(label: String, color: Int, onClick: () -> Unit): View = TextView(this).apply {
        text = label
        typeface = hand
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        gravity = Gravity.CENTER
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(0xCC22123A.toInt()); cornerRadius = 29f * dp; setStroke((2 * dp).toInt(), color)
        }
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }
}
