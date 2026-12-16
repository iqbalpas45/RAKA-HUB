package com.example.eyeguardmini.ptt

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.eyeguardmini.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Layar "PTT Keluarga".
 * Privasi: anggota hanya bisa masuk dengan KODE UNDANGAN keluarga (dibuat server, tidak bisa ditebak).
 * Orang tua membuat keluarga, lalu membagikan kode / link / QR ke anggota lain.
 */
class PttActivity : AppCompatActivity() {

    private lateinit var server: TextInputEditText
    private lateinit var name: TextInputEditText
    private lateinit var codeInput: TextInputEditText
    private lateinit var volumeSwitch: MaterialSwitch
    private lateinit var btnConnect: MaterialButton
    private lateinit var btnTalk: TextView
    private lateinit var statusText: TextView
    private lateinit var membersText: TextView
    private lateinit var settingsBox: View
    private lateinit var joinBox: View
    private lateinit var familyBox: View
    private lateinit var familyCode: TextView

    private var volumeKeyDown = false
    private val http by lazy { OkHttpClient.Builder().callTimeout(90, TimeUnit.SECONDS).build() }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) {
            PttService.connect(this)
        } else {
            toast(getString(R.string.ptt_need_mic))
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ptt)

        server = findViewById(R.id.pttServer)
        name = findViewById(R.id.pttName)
        codeInput = findViewById(R.id.pttCodeInput)
        volumeSwitch = findViewById(R.id.pttVolumeSwitch)
        btnConnect = findViewById(R.id.pttConnect)
        btnTalk = findViewById(R.id.pttTalk)
        statusText = findViewById(R.id.pttStatus)
        membersText = findViewById(R.id.pttMembers)
        settingsBox = findViewById(R.id.pttSettingsBox)
        joinBox = findViewById(R.id.pttJoinBox)
        familyBox = findViewById(R.id.pttFamilyBox)
        familyCode = findViewById(R.id.pttFamilyCode)

        val p = PttPrefs.get(this)
        server.setText(PttPrefs.server(p))
        name.setText(PttPrefs.name(p))
        volumeSwitch.isChecked = p.getBoolean(PttPrefs.KEY_VOLUME_PTT, true)
        settingsBox.isVisible = PttPrefs.name(p).isEmpty() || !PttPrefs.isServerValid(PttPrefs.server(p))

        findViewById<View>(R.id.pttBack).setOnClickListener { finish() }
        findViewById<View>(R.id.pttSettingsToggle).setOnClickListener {
            settingsBox.isVisible = !settingsBox.isVisible
        }
        volumeSwitch.setOnCheckedChangeListener { _, on ->
            p.edit().putBoolean(PttPrefs.KEY_VOLUME_PTT, on).apply()
        }
        findViewById<View>(R.id.pttBattery).setOnClickListener { askIgnoreBatteryOptimization() }

        findViewById<View>(R.id.pttJoin).setOnClickListener { joinWithCode(codeInput.text?.toString().orEmpty()) }
        findViewById<View>(R.id.pttCreate).setOnClickListener { askCreateFamily() }
        findViewById<View>(R.id.pttInvite).setOnClickListener { shareInvite() }
        findViewById<View>(R.id.pttQr).setOnClickListener { showQr() }
        findViewById<View>(R.id.pttLeave).setOnClickListener { confirmLeave() }

        btnConnect.setOnClickListener {
            if (PttService.state.value.running) {
                PttService.disconnect(this)
            } else {
                saveSettings()
                startConnect()
            }
        }

        btnTalk.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.isPressed = true; PttService.pressTalk() }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; PttService.releaseTalk() }
            }
            true
        }

        renderFamily()
        handleInviteIntent(intent)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PttService.state.collect { render(it) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleInviteIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        saveSettings()
        // Jangan biarkan mikrofon menyala jika layar ditinggal saat tombol masih ditahan
        if (volumeKeyDown || btnTalk.isPressed) {
            volumeKeyDown = false
            btnTalk.isPressed = false
            PttService.releaseTalk()
        }
    }

    // ---------- Kode undangan keluarga ----------

    /** Link rakahub://join?c=KODE&s=wss://server dari halaman undangan. */
    private fun handleInviteIntent(i: Intent?) {
        if (i == null) return
        val uri = i.data ?: return
        if (uri.scheme != "rakahub" || uri.host != "join") return
        i.data = null // jangan diproses ulang saat layar diputar
        val code = PttPrefs.normalizeCode(uri.getQueryParameter("c").orEmpty())
        val srv = uri.getQueryParameter("s").orEmpty().trim()
        if (!PttPrefs.isCodeValid(code)) {
            toast(getString(R.string.ptt_code_format))
            return
        }
        val p = PttPrefs.get(this)
        fun accept() {
            if (PttService.state.value.running) PttService.disconnect(this)
            val e = p.edit().putString(PttPrefs.KEY_CODE, code)
            if (PttPrefs.isServerValid(srv)) {
                e.putString(PttPrefs.KEY_SERVER, srv)
                server.setText(srv)
            }
            e.apply()
            renderFamily()
            toast(getString(R.string.ptt_invite_received))
            if (PttPrefs.name(p).isEmpty()) settingsBox.isVisible = true
        }
        val current = PttPrefs.code(p)
        if (PttPrefs.isCodeValid(current) && current != code) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ptt_replace_title)
                .setMessage(getString(R.string.ptt_replace_msg, PttPrefs.prettyCode(code)))
                .setPositiveButton(R.string.ptt_replace_yes) { _, _ -> accept() }
                .setNegativeButton(R.string.ptt_cancel, null)
                .show()
        } else {
            accept()
        }
    }

    private fun joinWithCode(raw: String) {
        val code = PttPrefs.normalizeCode(raw)
        if (!PttPrefs.isCodeValid(code)) {
            toast(getString(R.string.ptt_code_format))
            return
        }
        PttPrefs.get(this).edit().putString(PttPrefs.KEY_CODE, code).apply()
        codeInput.setText("")
        renderFamily()
        saveSettings()
        startConnect()
    }

    private fun askCreateFamily() {
        saveSettings()
        val srv = PttPrefs.server(PttPrefs.get(this))
        if (!PttPrefs.isServerValid(srv)) {
            settingsBox.isVisible = true
            toast(getString(R.string.ptt_need_server))
            return
        }
        val keyField = EditText(this).apply {
            hint = getString(R.string.ptt_create_key_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val wrap = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(keyField)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ptt_create_title)
            .setMessage(R.string.ptt_create_msg)
            .setView(wrap)
            .setPositiveButton(R.string.ptt_create_yes) { _, _ -> createFamily(srv, keyField.text.toString()) }
            .setNegativeButton(R.string.ptt_cancel, null)
            .show()
    }

    private fun createFamily(srv: String, key: String) {
        statusText.text = getString(R.string.ptt_creating)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val body = JSONObject().put("key", key).toString()
                        .toRequestBody("application/json".toMediaType())
                    val req = Request.Builder().url(PttPrefs.httpBase(srv) + "/family").post(body).build()
                    http.newCall(req).execute().use { res ->
                        val json = JSONObject(res.body?.string().orEmpty().ifEmpty { "{}" })
                        if (res.isSuccessful) Result.success(json.getString("code"))
                        else Result.failure(Exception(json.optString("error", "HTTP ${res.code}")))
                    }
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            result.onSuccess { code ->
                PttPrefs.get(this@PttActivity).edit().putString(PttPrefs.KEY_CODE, PttPrefs.normalizeCode(code)).apply()
                renderFamily()
                render(PttService.state.value)
                MaterialAlertDialogBuilder(this@PttActivity)
                    .setTitle(R.string.ptt_created_title)
                    .setMessage(getString(R.string.ptt_created_msg, code))
                    .setPositiveButton(R.string.ptt_invite) { _, _ -> shareInvite() }
                    .setNegativeButton(R.string.ptt_later, null)
                    .show()
            }.onFailure {
                render(PttService.state.value)
                toast(getString(R.string.ptt_create_failed, it.message ?: ""))
            }
        }
    }

    private fun shareInvite() {
        val p = PttPrefs.get(this)
        val code = PttPrefs.code(p)
        if (!PttPrefs.isCodeValid(code)) return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, PttPrefs.inviteText(code, PttPrefs.server(p)))
        }
        startActivity(Intent.createChooser(send, getString(R.string.ptt_invite)))
    }

    private fun showQr() {
        val p = PttPrefs.get(this)
        val code = PttPrefs.code(p)
        if (!PttPrefs.isCodeValid(code)) return
        val bmp = qrBitmap(PttPrefs.inviteLink(code, PttPrefs.server(p)), 720)
        val img = ImageView(this).apply {
            setImageBitmap(bmp)
            adjustViewBounds = true
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, 0)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.ptt_qr_title, PttPrefs.prettyCode(code)))
            .setMessage(R.string.ptt_qr_msg)
            .setView(img)
            .setPositiveButton(R.string.ptt_close, null)
            .show()
    }

    private fun qrBitmap(text: String, size: Int): Bitmap {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) {
            px[y * size + x] = if (m.get(x, y)) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    }

    private fun confirmLeave() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ptt_leave_title)
            .setMessage(R.string.ptt_leave_msg)
            .setPositiveButton(R.string.ptt_leave) { _, _ ->
                PttService.disconnect(this)
                PttPrefs.get(this).edit().remove(PttPrefs.KEY_CODE).apply()
                renderFamily()
            }
            .setNegativeButton(R.string.ptt_cancel, null)
            .show()
    }

    private fun renderFamily() {
        val code = PttPrefs.code(PttPrefs.get(this))
        val has = PttPrefs.isCodeValid(code)
        joinBox.isVisible = !has
        familyBox.isVisible = has
        btnConnect.isVisible = has
        btnTalk.isVisible = has
        if (has) familyCode.text = PttPrefs.prettyCode(code)
    }

    // ---------- Tombol volume sebagai PTT (hanya saat layar ini terbuka) ----------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && volumeSwitch.isChecked && PttService.state.value.connected) {
            if (event.repeatCount == 0 && !volumeKeyDown) {
                volumeKeyDown = true
                btnTalk.isPressed = true
                PttService.pressTalk()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && volumeKeyDown) {
            volumeKeyDown = false
            btnTalk.isPressed = false
            PttService.releaseTalk()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    // ---------- Koneksi ----------

    private fun saveSettings() {
        PttPrefs.get(this).edit()
            .putString(PttPrefs.KEY_SERVER, server.text?.toString()?.trim())
            .putString(PttPrefs.KEY_NAME, name.text?.toString()?.trim())
            .apply()
    }

    private fun startConnect() {
        val p = PttPrefs.get(this)
        if (!PttPrefs.isComplete(p)) {
            if (PttPrefs.name(p).isEmpty() || !PttPrefs.isServerValid(PttPrefs.server(p))) settingsBox.isVisible = true
            toast(getString(R.string.ptt_need_settings))
            return
        }
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            settingsBox.isVisible = false
            PttService.connect(this)
        } else {
            permLauncher.launch(missing.toTypedArray())
        }
    }

    @SuppressLint("BatteryLife")
    private fun askIgnoreBatteryOptimization() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast(getString(R.string.ptt_battery_ok))
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun render(s: PttState) {
        btnConnect.text = getString(if (s.running) R.string.ptt_disconnect else R.string.ptt_connect)
        btnTalk.isEnabled = s.connected
        btnTalk.alpha = if (s.connected) 1f else 0.45f
        val has = PttPrefs.hasFamily(PttPrefs.get(this))

        statusText.text = when {
            s.meTalking -> getString(R.string.ptt_you_talking)
            s.waiting -> getString(R.string.ptt_waiting)
            s.talker != null -> getString(R.string.ptt_someone_talking, s.talker)
            s.message != null -> s.message
            s.connected -> getString(R.string.ptt_connected)
            !has -> getString(R.string.ptt_no_family)
            else -> getString(R.string.ptt_offline)
        }
        btnTalk.text = getString(
            when {
                s.meTalking -> R.string.ptt_btn_talking
                s.talker != null -> R.string.ptt_btn_listening
                else -> R.string.ptt_btn_hold
            }
        )
        btnTalk.isActivated = s.meTalking

        membersText.text = if (s.members.isEmpty()) "" else
            getString(R.string.ptt_members, s.members.size, s.members.joinToString(" · "))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
