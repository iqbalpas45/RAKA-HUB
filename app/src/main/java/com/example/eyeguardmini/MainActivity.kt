package com.example.eyeguardmini

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var btnToggle: MaterialButton
    private lateinit var distanceText: TextView
    private lateinit var distanceChip: TextView
    private lateinit var statsToday: TextView
    private lateinit var statsWeek: TextView
    private var photoPreview: ImageView? = null
    private var photoStatus: TextView? = null
    private var btnClearPhoto: MaterialButton? = null
    private var btnRecordVoice: MaterialButton? = null
    private var btnClearVoice: MaterialButton? = null
    private var voiceStatus: TextView? = null
    private var btnRecordSchedule: MaterialButton? = null
    private var btnClearSchedule: MaterialButton? = null
    private var scheduleVoiceStatus: TextView? = null
    private var scheduleSwitch: MaterialSwitch? = null
    private var scheduleHoursSlider: Slider? = null
    private var scheduleHoursText: TextView? = null
    private val pickWarningAudio =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importAudio(uri, TARGET_WARNING)
        }
    private val pickBreakAudio =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importAudio(uri, TARGET_BREAK)
        }

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: Exception) {
            // sebagian penyedia galeri tidak mendukung izin permanen
        }
        prefs.edit().putString(EyeGuardPrefs.KEY_PHOTO_URI, uri.toString()).apply()
        updatePhotoUi()
    }

    private var meetLink: TextInputEditText? = null
    private var updateStatus: TextView? = null
    private var btnCheckUpdate: MaterialButton? = null
    private var btnInstallUpdate: MaterialButton? = null

    private lateinit var prefs: SharedPreferences
    private var pendingStart = false
    private var pendingUpdate: UpdateChecker.Info? = null
    private var autoCheckedUpdate = false
    private val io: ExecutorService = Executors.newSingleThreadExecutor()

    private val overlayLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (canDrawOverlays()) {
            if (pendingStart) {
                pendingStart = false
                continueStart()
            }
        } else {
            pendingStart = false
            toast(getString(R.string.toast_overlay_needed))
        }
        updateUi()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.CAMERA] == true) {
            startServiceNow()
        } else {
            toast(getString(R.string.toast_camera_needed))
            updateUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(EyeGuardPrefs.PREFS, MODE_PRIVATE)

        statusText = findViewById(R.id.statusText)
        statusDot = findViewById(R.id.statusDot)
        btnToggle = findViewById(R.id.btnToggle)
        distanceText = findViewById(R.id.distanceText)
        distanceChip = findViewById(R.id.distanceChip)
        statsToday = findViewById(R.id.statsToday)
        statsWeek = findViewById(R.id.statsWeek)

        val savedCm = prefs.getInt(
            EyeGuardPrefs.KEY_DISTANCE_CM,
            EyeGuardPrefs.DEFAULT_DISTANCE_CM
        ).coerceIn(EyeGuardPrefs.MIN_DISTANCE_CM, EyeGuardPrefs.MAX_DISTANCE_CM)
        showDistance(savedCm)

        btnToggle.setOnClickListener {
            if (prefs.getBoolean(EyeGuardPrefs.KEY_RUNNING, false)) {
                stopProtection()
            } else {
                attemptStart()
            }
        }
        findViewById<View>(R.id.tileDistance).setOnClickListener {
            openSettings(R.id.sectionDistance)
        }
        findViewById<View>(R.id.tileSound).setOnClickListener {
            openSettings(R.id.sectionVoice)
        }
        findViewById<View>(R.id.tilePhoto).setOnClickListener {
            openSettings(R.id.sectionPhoto)
        }
        findViewById<View>(R.id.tileBreak).setOnClickListener {
            openSettings(R.id.sectionBreak)
        }
        findViewById<View>(R.id.tileMeet).setOnClickListener {
            openSettings(R.id.sectionMeet)
        }
        findViewById<View>(R.id.tileTools).setOnClickListener {
            openSettings(R.id.sectionTools)
        }
    findViewById<View>(R.id.btnPtt).setOnClickListener {
        startActivity(Intent(this, com.example.eyeguardmini.ptt.PttActivity::class.java))
    }

        autoStartProtection()

        if (intent?.getBooleanExtra(EXTRA_AUTOSTART, false) == true) {
            attemptStart()
        }
    }

    override fun onResume() {
        super.onResume()
        updateUi()
        updateStats()
        if (!autoCheckedUpdate) {
            autoCheckedUpdate = true
            checkForUpdate()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }

    private fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(this)

    private fun attemptStart() {
        pendingStart = true
        if (!canDrawOverlays()) {
            toast(getString(R.string.toast_overlay_needed))
            overlayLauncher.launch(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        continueStart()
    }

    private fun continueStart() {
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            startServiceNow()
        }
    }

    private fun startServiceNow(showToast: Boolean = true) {
        pendingStart = false
        val intent = Intent(this, DistanceCheckService::class.java).apply {
            action = DistanceCheckService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
        prefs.edit()
            .putBoolean(EyeGuardPrefs.KEY_RUNNING, true)
            .putBoolean(EyeGuardPrefs.KEY_AUTO_START, true)
            .apply()
        if (showToast) toast(getString(R.string.toast_started))
        updateUi()
        EyeGuardWidgetProvider.updateAll(this)
    }

    /**
     * Perlindungan langsung menyala saat aplikasi dibuka, tanpa perlu menekan tombol.
     * Tombol hanya dipakai untuk menghentikan; setelah dihentikan, perlindungan tidak
     * menyala sendiri sampai Anda menekan Mulai lagi.
     */
    private fun autoStartProtection() {
        if (prefs.getBoolean(EyeGuardPrefs.KEY_RUNNING, false)) return
        if (!prefs.getBoolean(EyeGuardPrefs.KEY_AUTO_START, true)) return
        if (!canDrawOverlays()) return

        val hasCamera = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        val hasNotification = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        if (!hasCamera || !hasNotification) return

        try {
            startServiceNow(showToast = false)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun stopProtection() {
        val intent = Intent(this, DistanceCheckService::class.java).apply {
            action = DistanceCheckService.ACTION_STOP
        }
        startService(intent)
        prefs.edit()
            .putBoolean(EyeGuardPrefs.KEY_RUNNING, false)
            .putBoolean(EyeGuardPrefs.KEY_AUTO_START, false)
            .apply()
        toast(getString(R.string.toast_stopped))
        updateUi()
        EyeGuardWidgetProvider.updateAll(this)
    }

    private fun updateUi() {
        val running = prefs.getBoolean(EyeGuardPrefs.KEY_RUNNING, false)
        val accent = ContextCompat.getColor(this, if (running) R.color.status_on else R.color.status_off)

        statusText.text = getString(
            if (running) R.string.status_active else R.string.status_inactive
        )
        statusText.setTextColor(accent)
        statusDot.backgroundTintList = ColorStateList.valueOf(accent)

        btnToggle.text = getString(
            if (running) R.string.action_stop else R.string.action_start
        )
        btnToggle.setIconResource(if (running) R.drawable.ic_stop else R.drawable.ic_play)
        btnToggle.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (running) R.color.surface_2 else R.color.mint)
        )
        val toggleForeground = ContextCompat.getColor(
            this,
            if (running) R.color.text else R.color.on_mint
        )
        btnToggle.setTextColor(toggleForeground)
        btnToggle.iconTint = ColorStateList.valueOf(toggleForeground)

        EyeGuardWidgetProvider.updateAll(this)
    }

    private fun openSettings(sectionId: Int) {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_settings, null)
        dialog.setContentView(view)
        bindSettings(view)
        val scroll = view.findViewById<ScrollView>(R.id.sheetScroll)
        val target = view.findViewById<View>(sectionId)
        if (target != null) {
            scroll.post { scroll.smoothScrollTo(0, target.top) }
        }
        dialog.setOnDismissListener { clearSettingsRefs() }
        dialog.show()
    }

    private fun bindSettings(root: View) {
        val slider = root.findViewById<Slider>(R.id.distanceSlider)
        val sliderText = root.findViewById<TextView>(R.id.distanceSliderText)
        val savedCm = prefs.getInt(
            EyeGuardPrefs.KEY_DISTANCE_CM,
            EyeGuardPrefs.DEFAULT_DISTANCE_CM
        ).coerceIn(EyeGuardPrefs.MIN_DISTANCE_CM, EyeGuardPrefs.MAX_DISTANCE_CM)
        slider.valueFrom = EyeGuardPrefs.MIN_DISTANCE_CM.toFloat()
        slider.valueTo = EyeGuardPrefs.MAX_DISTANCE_CM.toFloat()
        slider.stepSize = 1f
        slider.value = savedCm.toFloat()
        sliderText.text = getString(R.string.distance_value, savedCm)
        slider.addOnChangeListener { _, value, fromUser ->
            val cm = value.toInt()
            if (fromUser) {
                prefs.edit().putInt(EyeGuardPrefs.KEY_DISTANCE_CM, cm).apply()
                EyeGuardWidgetProvider.updateAll(this)
            }
            sliderText.text = getString(R.string.distance_value, cm)
            showDistance(cm)
        }

        val sound = root.findViewById<MaterialSwitch>(R.id.soundSwitch)
        sound.isChecked = prefs.getBoolean(EyeGuardPrefs.KEY_SOUND, true)
        sound.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(EyeGuardPrefs.KEY_SOUND, checked).apply()
        }

        val childName = root.findViewById<TextInputEditText>(R.id.childName)
        childName.setText(
            prefs.getString(EyeGuardPrefs.KEY_CHILD_NAME, EyeGuardPrefs.DEFAULT_CHILD_NAME)
        )
        childName.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                prefs.edit()
                    .putString(EyeGuardPrefs.KEY_CHILD_NAME, s?.toString()?.trim().orEmpty())
                    .apply()
            }
        })

        setupWarningMedia(root)
        setupBreakSettings(root)
        setupScheduleBlock(root)
        setupMeetLink(root)
        setupTools(root)
        updatePhotoUi()
        updateVoiceUi()
        updateScheduleVoiceUi()
    }

    private fun clearSettingsRefs() {
        photoPreview = null
        photoStatus = null
        btnClearPhoto = null
        btnRecordVoice = null
        btnClearVoice = null
        voiceStatus = null
        btnRecordSchedule = null
        btnClearSchedule = null
        scheduleVoiceStatus = null
        scheduleSwitch = null
        scheduleHoursSlider = null
        scheduleHoursText = null
        meetLink = null
        updateStatus = null
        btnCheckUpdate = null
        btnInstallUpdate = null
    }

    private fun setupTools(root: View) {
        updateStatus = root.findViewById(R.id.updateStatus)
        btnCheckUpdate = root.findViewById(R.id.btnCheckUpdate)
        btnInstallUpdate = root.findViewById(R.id.btnInstallUpdate)

        val autoJoinSwitch = root.findViewById<MaterialSwitch>(R.id.autoJoinSwitch)
        autoJoinSwitch.isChecked = prefs.getBoolean(EyeGuardPrefs.KEY_AUTO_JOIN, true)
        autoJoinSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(EyeGuardPrefs.KEY_AUTO_JOIN, checked).apply()
        }

        root.findViewById<MaterialButton>(R.id.btnAccessibility).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                toast(getString(R.string.auto_join_hint))
            }
        }

        root.findViewById<MaterialButton>(R.id.btnFindHub).setOnClickListener { openFindHub() }

        btnCheckUpdate?.setOnClickListener { checkForUpdate() }
        btnInstallUpdate?.setOnClickListener { downloadUpdate() }
        updateStatus?.text = getString(R.string.update_idle, BuildConfig.VERSION_NAME)
    }

    private fun openFindHub() {
        val launch = packageManager.getLaunchIntentForPackage(FIND_HUB_PACKAGE)
        if (launch != null) {
            try {
                startActivity(launch)
                return
            } catch (e: Exception) {
                // lanjut ke web
            }
        }
        try {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/android/find")
                )
            )
        } catch (e: Exception) {
            toast(getString(R.string.find_hub_missing))
        }
    }

    private fun setupMeetLink(root: View) {
        val link = root.findViewById<TextInputEditText>(R.id.meetLink)
        meetLink = link
        link.setText(prefs.getString(EyeGuardPrefs.KEY_MEET_LINK, ""))
        link.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                prefs.edit()
                    .putString(EyeGuardPrefs.KEY_MEET_LINK, s?.toString()?.trim().orEmpty())
                    .apply()
            }
        })
        root.findViewById<MaterialButton>(R.id.btnOpenMeet).setOnClickListener { openMeet() }
    }

    private fun openMeet() {
        val raw = meetLink?.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) {
            toast(getString(R.string.meet_empty))
            return
        }
        val normalized = when {
            raw.startsWith("https://meet.google.com/") || raw.startsWith("http://meet.google.com/") -> raw
            raw.startsWith("meet.google.com/") -> "https://$raw"
            raw.matches(Regex("[a-z]{3}-[a-z]{4}-[a-z]{3}")) -> "https://meet.google.com/$raw"
            else -> ""
        }
        if (normalized.isEmpty()) {
            toast(getString(R.string.meet_invalid))
            return
        }

        val uri = Uri.parse(normalized)
        val inMeet = Intent(Intent.ACTION_VIEW, uri).setPackage(MEET_PACKAGE)
        try {
            startActivity(inMeet)
        } catch (e: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (e2: Exception) {
                toast(getString(R.string.meet_invalid))
            }
        }
    }

    private fun setupBreakSettings(root: View) {
        val breakSwitch = root.findViewById<MaterialSwitch>(R.id.breakSwitch)
        val breakLimitSlider = root.findViewById<Slider>(R.id.breakLimitSlider)
        val breakLimitText = root.findViewById<TextView>(R.id.breakLimitText)
        val breakDurationSlider = root.findViewById<Slider>(R.id.breakDurationSlider)
        val breakDurationText = root.findViewById<TextView>(R.id.breakDurationText)
        val btnBreakNow = root.findViewById<MaterialButton>(R.id.btnBreakNow)

        breakSwitch.isChecked = prefs.getBoolean(EyeGuardPrefs.KEY_BREAK_ENABLED, true)
        breakSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(EyeGuardPrefs.KEY_BREAK_ENABLED, checked).apply()
        }

        val limit = prefs.getInt(
            EyeGuardPrefs.KEY_BREAK_LIMIT_MIN,
            EyeGuardPrefs.DEFAULT_BREAK_LIMIT_MIN
        ).coerceIn(EyeGuardPrefs.MIN_BREAK_LIMIT_MIN, EyeGuardPrefs.MAX_BREAK_LIMIT_MIN)
        breakLimitSlider.valueFrom = EyeGuardPrefs.MIN_BREAK_LIMIT_MIN.toFloat()
        breakLimitSlider.valueTo = EyeGuardPrefs.MAX_BREAK_LIMIT_MIN.toFloat()
        breakLimitSlider.stepSize = 5f
        breakLimitSlider.value = limit.toFloat()
        breakLimitText.text = getString(R.string.break_limit, limit)
        breakLimitSlider.addOnChangeListener { _, value, fromUser ->
            val minutes = value.toInt()
            breakLimitText.text = getString(R.string.break_limit, minutes)
            if (fromUser) {
                prefs.edit().putInt(EyeGuardPrefs.KEY_BREAK_LIMIT_MIN, minutes).apply()
            }
        }

        val duration = prefs.getInt(
            EyeGuardPrefs.KEY_BREAK_MIN,
            EyeGuardPrefs.DEFAULT_BREAK_MIN
        ).coerceIn(EyeGuardPrefs.MIN_BREAK_MIN, EyeGuardPrefs.MAX_BREAK_MIN)
        breakDurationSlider.valueFrom = EyeGuardPrefs.MIN_BREAK_MIN.toFloat()
        breakDurationSlider.valueTo = EyeGuardPrefs.MAX_BREAK_MIN.toFloat()
        breakDurationSlider.stepSize = 1f
        breakDurationSlider.value = duration.toFloat()
        breakDurationText.text = getString(R.string.break_duration, duration)
        breakDurationSlider.addOnChangeListener { _, value, fromUser ->
            val minutes = value.toInt()
            breakDurationText.text = getString(R.string.break_duration, minutes)
            if (fromUser) {
                prefs.edit().putInt(EyeGuardPrefs.KEY_BREAK_MIN, minutes).apply()
            }
        }

        btnBreakNow.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                toast(getString(R.string.overlay_permission_needed))
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (e: Exception) {
                    toast(getString(R.string.auto_join_hint))
                }
                return@setOnClickListener
            }
            if (!prefs.getBoolean(EyeGuardPrefs.KEY_RUNNING, false)) {
                // Mulai layanan lalu langsung blokir, agar tombol bekerja
                // meskipun perlindungan jarak belum aktif.
                val intent = Intent(this, DistanceCheckService::class.java).apply {
                    action = DistanceCheckService.ACTION_FORCE_BREAK
                }
                try {
                    startService(intent)
                } catch (e: Exception) {
                    toast(getString(R.string.break_needs_service))
                    return@setOnClickListener
                }
                toast(getString(R.string.break_started))
                return@setOnClickListener
            }
            val intent = Intent(this, DistanceCheckService::class.java).apply {
                action = DistanceCheckService.ACTION_FORCE_BREAK
            }
            startService(intent)
            toast(getString(R.string.break_started))
        }
    }

    private fun setupWarningMedia(root: View) {
        val btnPickPhoto = root.findViewById<MaterialButton>(R.id.btnPickPhoto)
        photoPreview = root.findViewById(R.id.photoPreview)
        photoStatus = root.findViewById(R.id.photoStatus)
        btnClearPhoto = root.findViewById(R.id.btnClearPhoto)
        btnRecordVoice = root.findViewById(R.id.btnRecordVoice)
        btnClearVoice = root.findViewById(R.id.btnClearVoice)
        voiceStatus = root.findViewById(R.id.voiceStatus)
        btnRecordSchedule = root.findViewById(R.id.btnRecordSchedule)
        btnClearSchedule = root.findViewById(R.id.btnClearSchedule)
        scheduleVoiceStatus = root.findViewById(R.id.scheduleVoiceStatus)

        btnPickPhoto.setOnClickListener { pickPhoto.launch(arrayOf("image/*")) }
        btnClearPhoto?.setOnClickListener {
            prefs.edit().remove(EyeGuardPrefs.KEY_PHOTO_URI).apply()
            updatePhotoUi()
        }

        btnRecordVoice?.setOnClickListener { pickWarningAudio.launch(arrayOf("audio/*")) }
        btnClearVoice?.setOnClickListener {
            voiceFile(TARGET_WARNING).delete()
            prefs.edit()
                .putBoolean(EyeGuardPrefs.KEY_VOICE_REC, false)
                .remove(EyeGuardPrefs.KEY_VOICE_FILE)
                .apply()
            updateVoiceUi()
        }

        btnRecordSchedule?.setOnClickListener { pickBreakAudio.launch(arrayOf("audio/*")) }
        btnClearSchedule?.setOnClickListener {
            voiceFile(TARGET_BREAK).delete()
            prefs.edit()
                .putBoolean(EyeGuardPrefs.KEY_VOICE_REC_SCHEDULE, false)
                .remove(EyeGuardPrefs.KEY_VOICE_FILE_SCHEDULE)
                .apply()
            updateScheduleVoiceUi()
        }

        updatePhotoUi()
        updateVoiceUi()
        updateScheduleVoiceUi()
    }


    private fun updatePhotoUi() {
        val uriString = prefs.getString(EyeGuardPrefs.KEY_PHOTO_URI, null)
        val uri = uriString?.let { Uri.parse(it) }
        val bitmap = uri?.let { loadPreview(it) }
        if (bitmap != null) {
            photoPreview?.setImageBitmap(bitmap)
            photoPreview?.visibility = View.VISIBLE
            photoStatus?.text = getString(R.string.photo_hint)
            btnClearPhoto?.visibility = View.VISIBLE
        } else {
            photoPreview?.setImageDrawable(null)
            photoPreview?.visibility = View.GONE
            photoStatus?.text = getString(R.string.photo_none)
            btnClearPhoto?.visibility = View.GONE
        }
    }

    private fun loadPreview(uri: Uri): android.graphics.Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            var scale = 1
            while (bounds.outWidth / scale > 1080) scale *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = scale }
            contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, options)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun updateVoiceUi() {
        val enabled = prefs.getBoolean(EyeGuardPrefs.KEY_VOICE_REC, false)
        val file = voiceFile(TARGET_WARNING)
        val hasAudio = enabled && file.exists() && file.length() > 0
        voiceStatus?.text = getString(
            if (hasAudio) R.string.voice_custom else R.string.voice_default
        )
        btnClearVoice?.visibility = if (hasAudio) View.VISIBLE else View.GONE
        btnRecordVoice?.setText(R.string.voice_record)
    }

    private fun updateScheduleVoiceUi() {
        val enabled = prefs.getBoolean(EyeGuardPrefs.KEY_VOICE_REC_SCHEDULE, false)
        val file = voiceFile(TARGET_BREAK)
        val hasAudio = enabled && file.exists() && file.length() > 0
        scheduleVoiceStatus?.text = getString(
            if (hasAudio) R.string.schedule_voice_custom
            else R.string.schedule_voice_default
        )
        btnClearSchedule?.visibility = if (hasAudio) View.VISIBLE else View.GONE
        btnRecordSchedule?.setText(R.string.voice_record)
    }

    private fun defaultVoiceName(target: String): String =
        if (target == TARGET_BREAK)
            EyeGuardPrefs.VOICE_FILE_NAME_SCHEDULE
        else
            EyeGuardPrefs.VOICE_FILE_NAME

    private fun voiceFile(target: String): File {
        val nameKey = if (target == TARGET_BREAK)
            EyeGuardPrefs.KEY_VOICE_FILE_SCHEDULE
        else
            EyeGuardPrefs.KEY_VOICE_FILE
        val name = prefs.getString(nameKey, null) ?: defaultVoiceName(target)
        return File(filesDir, name)
    }

    private fun importAudio(uri: Uri, target: String) {
        try {
            val base = if (target == TARGET_BREAK) "parent_voice_schedule" else "parent_voice"
            val fileName = "$base.${audioExtension(uri)}"
            val dest = File(filesDir, fileName)
            contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            } ?: throw IllegalStateException("audio stream kosong")

            filesDir.listFiles()?.forEach { old ->
                if (old.name.startsWith("$base.") && old.name != fileName) old.delete()
            }

            val enabledKey = if (target == TARGET_BREAK)
                EyeGuardPrefs.KEY_VOICE_REC_SCHEDULE
            else
                EyeGuardPrefs.KEY_VOICE_REC
            val nameKey = if (target == TARGET_BREAK)
                EyeGuardPrefs.KEY_VOICE_FILE_SCHEDULE
            else
                EyeGuardPrefs.KEY_VOICE_FILE
            prefs.edit()
                .putBoolean(enabledKey, dest.exists() && dest.length() > 0)
                .putString(nameKey, fileName)
                .apply()

            toast(getString(R.string.voice_upload_ok))
            updateVoiceUi()
            updateScheduleVoiceUi()
        } catch (e: Exception) {
            e.printStackTrace()
            toast(getString(R.string.voice_upload_failed))
        }
    }

    private fun audioExtension(uri: Uri): String {
        val mime = contentResolver.getType(uri)?.lowercase() ?: ""
        when {
            mime.contains("mpeg") || mime.contains("mp3") -> return "mp3"
            mime.contains("mp4") || mime.contains("m4a") || mime.contains("aac") -> return "m4a"
            mime.contains("wav") -> return "wav"
            mime.contains("ogg") -> return "ogg"
            mime.contains("webm") -> return "webm"
            mime.contains("amr") -> return "amr"
        }
        val displayName = try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
        val ext = displayName?.substringAfterLast('.', "")?.lowercase().orEmpty()
        return if (ext.isNotEmpty() && ext.length <= 5) ext else "mp3"
    }


    private fun setupScheduleBlock(root: View) {
        val switch = root.findViewById<MaterialSwitch>(R.id.scheduleSwitch)
        val slider = root.findViewById<Slider>(R.id.scheduleHoursSlider)
        scheduleSwitch = switch
        scheduleHoursSlider = slider
        scheduleHoursText = root.findViewById(R.id.scheduleHoursText)

        val saved = prefs.getInt(
            EyeGuardPrefs.KEY_SCHEDULE_HOURS,
            EyeGuardPrefs.DEFAULT_SCHEDULE_HOURS
        )
        slider.valueFrom = EyeGuardPrefs.MIN_SCHEDULE_HOURS.toFloat()
        slider.valueTo = EyeGuardPrefs.MAX_SCHEDULE_HOURS.toFloat()
        slider.stepSize = 1f
        slider.value = (if (saved > 0) saved else 3).toFloat()
        switch.isChecked = saved > 0

        switch.setOnCheckedChangeListener { _, checked ->
            val hours = slider.value.toInt()
            prefs.edit()
                .putInt(EyeGuardPrefs.KEY_SCHEDULE_HOURS, if (checked) hours else 0)
                .putLong(EyeGuardPrefs.KEY_SCHEDULE_LAST, System.currentTimeMillis())
                .apply()
            updateScheduleText()
        }
        slider.addOnChangeListener { _, value, fromUser ->
            if (fromUser && switch.isChecked) {
                prefs.edit()
                    .putInt(EyeGuardPrefs.KEY_SCHEDULE_HOURS, value.toInt())
                    .apply()
            }
            updateScheduleText()
        }
        updateScheduleText()
    }

    private fun updateScheduleText() {
        val slider = scheduleHoursSlider ?: return
        val switch = scheduleSwitch ?: return
        val hoursText = scheduleHoursText ?: return
        val hours = slider.value.toInt()
        hoursText.text = if (switch.isChecked) {
            getString(R.string.schedule_every, hours)
        } else {
            getString(R.string.schedule_hint)
        }
    }

    private fun updateStats() {
        val today = UsageStats.today(this)
        val week = UsageStats.lastSevenDaysTotal(this)
        statsToday.text = if (today.blocks == 0) {
            getString(R.string.summary_empty)
        } else {
            getString(
                R.string.summary_today,
                today.blocks,
                UsageStats.formatDuration(today.nearMs)
            )
        }
        statsWeek.text = getString(R.string.summary_week, week)
    }

    private fun showDistance(cm: Int) {
        distanceChip.text = getString(R.string.distance_chip, cm)
        distanceText.text = getString(R.string.distance_value, cm)
        distanceChip.text = getString(R.string.distance_chip, cm)
    }

    // ---------- Pembaruan ----------

    private fun checkForUpdate() {
        btnCheckUpdate?.isEnabled = false
        updateStatus?.text = getString(R.string.update_checking)

        io.execute {
            val info = UpdateChecker.fetch(EyeGuardPrefs.UPDATE_URL)
            runOnUiThread {
                btnCheckUpdate?.isEnabled = true
                if (info == null) {
                    updateStatus?.text = getString(R.string.update_failed)
                    btnInstallUpdate?.visibility = View.GONE
                    return@runOnUiThread
                }
                if (info.versionCode > BuildConfig.VERSION_CODE) {
                    pendingUpdate = info
                    val notes = info.notes?.let { " $it" } ?: ""
                    updateStatus?.text =
                        getString(R.string.update_available, info.versionName, notes)
                    btnInstallUpdate?.visibility = View.VISIBLE
                } else {
                    pendingUpdate = null
                    updateStatus?.text =
                        getString(R.string.update_latest, BuildConfig.VERSION_NAME)
                    btnInstallUpdate?.visibility = View.GONE
                }
            }
        }
    }

    private fun downloadUpdate() {
        val info = pendingUpdate ?: return
        btnInstallUpdate?.isEnabled = false
        updateStatus?.text = getString(R.string.update_downloading, 0)

        io.execute {
            val apk = UpdateChecker.download(this, info.apkUrl) { percent ->
                runOnUiThread {
                    updateStatus?.text = getString(R.string.update_downloading, percent)
                }
            }
            runOnUiThread {
                btnInstallUpdate?.isEnabled = true
                if (apk == null) {
                    updateStatus?.text = getString(R.string.update_download_failed)
                    return@runOnUiThread
                }
                updateStatus?.text = getString(R.string.update_ready)
                val opened = UpdateChecker.install(this, apk)
                if (!opened) toast(getString(R.string.update_permission))
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TARGET_WARNING = "warning"
        private const val TARGET_BREAK = "break"
        const val EXTRA_AUTOSTART = "autostart"
        private const val MEET_PACKAGE = "com.google.android.apps.meetings"
        private const val FIND_HUB_PACKAGE = "com.google.android.apps.adm"
    }
}
