package com.example.eyeguardmini

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class DistanceCheckService : Service(), LifecycleOwner {

    private lateinit var cameraExecutor: ExecutorService
    private lateinit var windowManager: WindowManager
    private lateinit var prefs: SharedPreferences
    private val mainHandler by lazy { Handler(mainLooper) }

    private var overlayView: View? = null
    private var isBlocked = false
    private var started = false

    private var cameraProvider: ProcessCameraProvider? = null
    private var faceDetector: FaceDetector? = null

    // Peredam kedip: butuh beberapa frame berturut-turut sebelum aksi diambil
    private var nearFrames = 0
    private var farFrames = 0

    // Peringatan suara
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var voicePlayer: MediaPlayer? = null
    private var blockStartedAt = 0L

    // Jeda istirahat (screen time)
    private var screenOn = true
    private var screenOnSince = 0L
    private var continuousUseMs = 0L
    private var breakUntil = 0L
    private var breakOverlay: View? = null
    private var breakCountdown: TextView? = null
    private var breakAudio: MediaPlayer? = null
    private var screenReceiver: BroadcastReceiver? = null
    private val repeatWarning = object : Runnable {
        override fun run() {
            if (!isBlocked) return
            playWarning()
            mainHandler.postDelayed(this, WARNING_REPEAT_MS)
        }
    }

    private val breakTicker = object : Runnable {
        override fun run() {
            checkBreak(SystemClock.elapsedRealtime())
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    override fun onCreate() {
        super.onCreate()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences(EyeGuardPrefs.PREFS, MODE_PRIVATE)
        cameraExecutor = Executors.newSingleThreadExecutor()
        initTextToSpeech()

        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        screenOn = powerManager.isInteractive
        screenOnSince = if (screenOn) SystemClock.elapsedRealtime() else 0L
        registerScreenStateReceiver()
        mainHandler.post(breakTicker)
    }

    private fun initTextToSpeech() {
        tts = TextToSpeech(this) { status ->
            if (status != TextToSpeech.SUCCESS) return@TextToSpeech
            val engine = tts ?: return@TextToSpeech
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            val result = engine.setLanguage(Locale("id", "ID"))
            if (result == TextToSpeech.LANG_MISSING_DATA ||
                result == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                // Bahasa Indonesia belum terpasang di mesin TTS — pakai bahasa bawaan HP
                engine.setLanguage(Locale.getDefault())
            }
            ttsReady = true
            if (isBlocked) speakWarning()
        }
    }

    /**
     * Memutar voice-over bawaan (res/raw/warning_voice.mp3) dengan jalur audio alarm
     * agar lantang. Bila berkas tidak ada, jatuh ke Text-to-Speech.
     */
    // ---------- Jeda istirahat ----------

    private fun registerScreenStateReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val now = SystemClock.elapsedRealtime()
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        if (screenOn) {
                            continuousUseMs += now - screenOnSince
                            screenOn = false
                        }
                    }
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                        if (!screenOn) {
                            screenOn = true
                            screenOnSince = now
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiver = receiver
    }

    private fun unregisterScreenStateReceiver() {
        screenReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: Exception) {
                // sudah dilepas
            }
        }
        screenReceiver = null
    }

    private fun checkBreak(now: Long) {
        if (breakUntil > 0L) {
            val remaining = breakUntil - now
            if (remaining <= 0L) endBreak(now) else updateBreakCountdown(remaining)
            return
        }
        checkScheduledBlock()
        if (breakUntil > 0L) return

        if (!prefs.getBoolean(EyeGuardPrefs.KEY_BREAK_ENABLED, true)) return

        val limitMs = prefs.getInt(
            EyeGuardPrefs.KEY_BREAK_LIMIT_MIN,
            EyeGuardPrefs.DEFAULT_BREAK_LIMIT_MIN
        ).coerceIn(
            EyeGuardPrefs.MIN_BREAK_LIMIT_MIN,
            EyeGuardPrefs.MAX_BREAK_LIMIT_MIN
        ).toLong() * 60_000L

        val used = continuousUseMs + if (screenOn) now - screenOnSince else 0L
        if (used >= limitMs) startBreak(now)
    }

    /**
     * Blokir berkala: setiap N jam layar diblokir dan suara peringatan diputar
     * berulang selama durasi jeda.
     */
    private fun checkScheduledBlock() {
        val hours = prefs.getInt(
            EyeGuardPrefs.KEY_SCHEDULE_HOURS,
            EyeGuardPrefs.DEFAULT_SCHEDULE_HOURS
        )
        if (hours <= 0) return

        val nowWall = System.currentTimeMillis()
        val last = prefs.getLong(EyeGuardPrefs.KEY_SCHEDULE_LAST, 0L)
        if (last <= 0L) {
            prefs.edit().putLong(EyeGuardPrefs.KEY_SCHEDULE_LAST, nowWall).apply()
            return
        }
        if (nowWall - last < hours * 3_600_000L) return

        prefs.edit().putLong(EyeGuardPrefs.KEY_SCHEDULE_LAST, nowWall).apply()
        UsageStats.recordBlock(this)
        startBreak(SystemClock.elapsedRealtime())
    }

    private fun startBreak(now: Long) {
        if (breakOverlay != null) return
        val minutes = prefs.getInt(
            EyeGuardPrefs.KEY_BREAK_MIN,
            EyeGuardPrefs.DEFAULT_BREAK_MIN
        ).coerceIn(EyeGuardPrefs.MIN_BREAK_MIN, EyeGuardPrefs.MAX_BREAK_MIN)
        breakUntil = now + minutes * 60_000L

        @Suppress("DEPRECATION")
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.CENTER

        val (root, content) = createOverlayRoot()

        val title = TextView(this).apply {
            text = getString(R.string.break_title, currentChildName())
            setTextColor(Color.parseColor("#3DDC84"))
            textSize = 24f
            gravity = Gravity.CENTER
        }
        val message = TextView(this).apply {
            text = getString(R.string.break_message)
            setTextColor(Color.WHITE)
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(0, 22, 0, 0)
        }
        val countdown = TextView(this).apply {
            setTextColor(Color.parseColor("#FFC857"))
            textSize = 44f
            gravity = Gravity.CENTER
            setPadding(0, 26, 0, 0)
        }
        breakCountdown = countdown

        content.addView(title)
        content.addView(message)
        content.addView(countdown)

        updateBreakCountdown(minutes * 60_000L)

        try {
            windowManager.addView(root, params)
            breakOverlay = root
            startBreakAudio()
        } catch (e: Exception) {
            e.printStackTrace()
            breakOverlay = null
            breakCountdown = null
            breakUntil = 0L
        }
    }

    /**
     * Latar layar blokir: foto pilihan orang tua bila ada, dengan lapisan gelap
     * agar teks tetap terbaca. Tanpa foto memakai warna gelap, bukan hitam pekat.
     */
    private fun createOverlayRoot(): Pair<FrameLayout, LinearLayout> {
        val frame = FrameLayout(this)
        var hasPhoto = false
        val uriString = prefs.getString(EyeGuardPrefs.KEY_PHOTO_URI, null)
        if (!uriString.isNullOrBlank()) {
            try {
                val bitmap = contentResolver.openInputStream(Uri.parse(uriString))?.use {
                    BitmapFactory.decodeStream(it)
                }
                if (bitmap != null) {
                    val image = ImageView(this).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        setImageBitmap(bitmap)
                    }
                    frame.addView(
                        image,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    )
                    val scrim = View(this).apply {
                        setBackgroundColor(Color.parseColor("#B3050B08"))
                    }
                    frame.addView(
                        scrim,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    )
                    hasPhoto = true
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        if (!hasPhoto) {
            frame.setBackgroundColor(Color.parseColor("#0B1512"))
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(60, 60, 60, 60)
        }
        frame.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        return frame to content
    }

    private fun startBreakAudio() {
        if (!prefs.getBoolean(EyeGuardPrefs.KEY_SOUND, true)) return
        stopBreakAudio()
        try {
            val player = MediaPlayer()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            val recorded = recordedVoiceFile(
                EyeGuardPrefs.KEY_VOICE_REC_SCHEDULE,
                EyeGuardPrefs.KEY_VOICE_FILE_SCHEDULE,
                EyeGuardPrefs.VOICE_FILE_NAME_SCHEDULE
            )
            if (recorded != null) {
                player.setDataSource(recorded.absolutePath)
            } else {
                val resId = resources.getIdentifier("break_voice", "raw", packageName)
                if (resId == 0) {
                    speakScheduleWarning()
                    return
                }
                resources.openRawResourceFd(resId).use { afd ->
                    player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                }
            }
            player.isLooping = true
            player.setVolume(1f, 1f)
            player.prepare()
            player.start()
            breakAudio = player
        } catch (e: Exception) {
            e.printStackTrace()
            stopBreakAudio()
            speakScheduleWarning()
        }
    }

    private fun speakScheduleWarning() {
        if (!prefs.getBoolean(EyeGuardPrefs.KEY_SOUND, true)) return
        if (!ttsReady) return
        tts?.speak(
            getString(R.string.schedule_speech, currentChildName()),
            TextToSpeech.QUEUE_FLUSH,
            null,
            "eyeguard-schedule"
        )
    }

    private fun stopBreakAudio() {
        breakAudio?.let {
            try {
                it.isLooping = false
                if (it.isPlaying) it.stop()
            } catch (e: Exception) {
                // abaikan
            }
            it.release()
        }
        breakAudio = null
    }

    private fun updateBreakCountdown(remainingMs: Long) {
        val totalSeconds = (remainingMs / 1000).coerceAtLeast(0)
        breakCountdown?.text = String.format(
            Locale.getDefault(),
            "%02d:%02d",
            totalSeconds / 60,
            totalSeconds % 60
        )
    }

    private fun endBreak(now: Long) {
        breakUntil = 0L
        continuousUseMs = 0L
        screenOnSince = if (screenOn) now else 0L
        stopBreakAudio()
        hideBreakOverlay()
    }

    private fun hideBreakOverlay() {
        breakCountdown = null
        breakOverlay?.let {
            try {
                windowManager.removeView(it)
            } catch (e: Exception) {
                // sudah hilang
            }
        }
        breakOverlay = null
    }

    private fun currentChildName(): String = prefs
        .getString(EyeGuardPrefs.KEY_CHILD_NAME, EyeGuardPrefs.DEFAULT_CHILD_NAME)
        ?.trim()
        .orEmpty()
        .ifEmpty { EyeGuardPrefs.DEFAULT_CHILD_NAME }

    private fun playWarning() {
        if (!prefs.getBoolean(EyeGuardPrefs.KEY_SOUND, true)) return
        val recorded = recordedVoiceFile(
            EyeGuardPrefs.KEY_VOICE_REC,
            EyeGuardPrefs.KEY_VOICE_FILE,
            EyeGuardPrefs.VOICE_FILE_NAME
        )
        if (recorded != null) {
            playFile(recorded)
            return
        }
        val resId = resources.getIdentifier("warning_voice", "raw", packageName)
        // Rekaman bawaan hanya memanggil nama default; nama lain dibacakan TTS.
        if (resId == 0 || currentChildName() != EyeGuardPrefs.DEFAULT_CHILD_NAME) {
            speakWarning()
            return
        }
        try {
            releaseVoicePlayer()
            val player = MediaPlayer()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            resources.openRawResourceFd(resId).use { afd ->
                player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
            player.setVolume(1f, 1f)
            player.setOnCompletionListener { releaseVoicePlayer() }
            player.prepare()
            player.start()
            voicePlayer = player
        } catch (e: Exception) {
            e.printStackTrace()
            releaseVoicePlayer()
            speakWarning()
        }
    }

    private fun recordedVoiceFile(
        prefKey: String,
        nameKey: String,
        defaultName: String
    ): File? {
        if (!prefs.getBoolean(prefKey, false)) return null
        val name = prefs.getString(nameKey, null) ?: defaultName
        val file = File(filesDir, name)
        return if (file.exists() && file.length() > 0) file else null
    }

    private fun playFile(file: File) {
        try {
            releaseVoicePlayer()
            val player = MediaPlayer()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setDataSource(file.absolutePath)
            player.setVolume(1f, 1f)
            player.setOnCompletionListener { releaseVoicePlayer() }
            player.prepare()
            player.start()
            voicePlayer = player
        } catch (e: Exception) {
            e.printStackTrace()
            releaseVoicePlayer()
            speakWarning()
        }
    }

    private fun releaseVoicePlayer() {
        voicePlayer?.let {
            try {
                if (it.isPlaying) it.stop()
            } catch (e: Exception) {
                // abaikan
            }
            it.release()
        }
        voicePlayer = null
    }

    private fun speakWarning() {
        if (!prefs.getBoolean(EyeGuardPrefs.KEY_SOUND, true)) return
        if (!ttsReady) return
        tts?.speak(
            getString(R.string.warning_speech_name, currentChildName()),
            TextToSpeech.QUEUE_FLUSH,
            null,
            "eyeguard-warning"
        )
    }

    private fun stopSpeaking() {
        mainHandler.removeCallbacks(repeatWarning)
        releaseVoicePlayer()
        tts?.stop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_FORCE_BREAK) {
            if (!started) {
                started = true
                startForegroundServiceNotification()
            }
            startBreak(SystemClock.elapsedRealtime())
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_STOP) {
            prefs.edit()
                .putBoolean(EyeGuardPrefs.KEY_RUNNING, false)
                .putBoolean(EyeGuardPrefs.KEY_AUTO_START, false)
                .apply()
            EyeGuardWidgetProvider.updateAll(this)
            stopProtection()
            return START_NOT_STICKY
        }

        prefs.edit().putBoolean(EyeGuardPrefs.KEY_RUNNING, true).apply()
        EyeGuardWidgetProvider.updateAll(this)
        if (!started) {
            started = true
            startForegroundServiceNotification()
            startCameraAndDetection()
        }
        return START_NOT_STICKY
    }

    private fun startForegroundServiceNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getBroadcast(
            this,
            1,
            Intent(this, StopServiceReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.notification_stop), stopIntent)
            .build()

        // Tipe foreground service kamera baru tersedia sejak Android 11 (API 30).
        // Android 14 mewajibkan tipenya disebutkan saat startForeground.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startCameraAndDetection() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val provider = try {
                cameraProviderFuture.get()
            } catch (e: Exception) {
                e.printStackTrace()
                stopProtection()
                return@addListener
            }
            cameraProvider = provider

            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            val detectorOptions = FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setMinFaceSize(0.15f)
                .build()
            val detector = FaceDetection.getClient(detectorOptions)
            faceDetector = detector

            imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                processImageProxy(detector, imageProxy)
            }

            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, imageAnalysis)
            } catch (exc: Exception) {
                exc.printStackTrace()
                stopProtection()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** Ambang rasio wajah diturunkan dari jarak (cm) yang dipilih pengguna. */
    private fun currentNearRatio(): Float {
        val cm = prefs.getInt(
            EyeGuardPrefs.KEY_DISTANCE_CM,
            EyeGuardPrefs.DEFAULT_DISTANCE_CM
        ).coerceIn(EyeGuardPrefs.MIN_DISTANCE_CM, EyeGuardPrefs.MAX_DISTANCE_CM)
        return EyeGuardPrefs.ratioForDistanceCm(cm)
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun processImageProxy(detector: FaceDetector, imageProxy: ImageProxy) {
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }
        val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        detector.process(image)
            .addOnSuccessListener { faces ->
                if (faces.isEmpty()) {
                    onFaceAway()
                    return@addOnSuccessListener
                }
                val bounds = faces[0].boundingBox
                val ratio = bounds.width().toFloat() / imageProxy.width.toFloat()
                if (ratio > currentNearRatio()) onFaceNear() else onFaceAway()
            }
            .addOnFailureListener {
                // Abaikan error minor saat deteksi
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }

    private fun onFaceNear() {
        farFrames = 0
        nearFrames++
        if (nearFrames >= NEAR_FRAMES_REQUIRED) {
            showBlockOverlay()
        }
    }

    private fun onFaceAway() {
        nearFrames = 0
        farFrames++
        if (farFrames >= FAR_FRAMES_REQUIRED) {
            hideBlockOverlay()
        }
    }

    private fun showBlockOverlay() {
        if (isBlocked) return
        isBlocked = true

        UsageStats.recordBlock(this)
        blockStartedAt = SystemClock.elapsedRealtime()

        playWarning()
        mainHandler.removeCallbacks(repeatWarning)
        mainHandler.postDelayed(repeatWarning, WARNING_REPEAT_MS)

        mainHandler.post {
            if (overlayView == null) {
                @Suppress("DEPRECATION")
                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    WindowManager.LayoutParams.TYPE_PHONE

                val layoutParams = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT
                )
                layoutParams.gravity = Gravity.CENTER

                val (layout, content) = createOverlayRoot()

                val title = TextView(this).apply {
                    text = getString(R.string.overlay_title_name, currentChildName())
                    setTextColor(Color.parseColor("#FFC857"))
                    textSize = 22f
                    gravity = Gravity.CENTER
                }

                val message = TextView(this).apply {
                    text = getString(R.string.overlay_message)
                    setTextColor(Color.WHITE)
                    textSize = 24f
                    gravity = Gravity.CENTER
                    setPadding(0, 26, 0, 0)
                }

                val hint = TextView(this).apply {
                    text = getString(R.string.overlay_hint)
                    setTextColor(Color.parseColor("#9CB3AA"))
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setPadding(0, 30, 0, 0)
                }

                content.addView(title)
                content.addView(message)
                content.addView(hint)
                overlayView = layout

                try {
                    windowManager.addView(overlayView, layoutParams)
                } catch (e: Exception) {
                    e.printStackTrace()
                    overlayView = null
                }
            }
        }
    }

    private fun hideBlockOverlay() {
        if (!isBlocked) return
        isBlocked = false

        if (blockStartedAt > 0L) {
            UsageStats.addNearMillis(this, SystemClock.elapsedRealtime() - blockStartedAt)
            blockStartedAt = 0L
        }

        stopSpeaking()

        mainHandler.post {
            overlayView?.let {
                try {
                    windowManager.removeView(it)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                overlayView = null
            }
        }
    }

    private fun stopProtection() {
        nearFrames = 0
        farFrames = 0
        hideBlockOverlay()
        stopBreakAudio()
        hideBreakOverlay()
        breakUntil = 0L

        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        cameraProvider = null

        faceDetector?.close()
        faceDetector = null

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        hideBlockOverlay()
        stopBreakAudio()
        hideBreakOverlay()
        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        faceDetector?.close()
        faceDetector = null
        prefs.edit().putBoolean(EyeGuardPrefs.KEY_RUNNING, false).apply()
        EyeGuardWidgetProvider.updateAll(this)
        unregisterScreenStateReceiver()
        mainHandler.removeCallbacks(breakTicker)
        hideBreakOverlay()
        stopSpeaking()
        tts?.shutdown()
        tts = null
        ttsReady = false
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        cameraExecutor.shutdown()
    }

    companion object {
        const val ACTION_START = "com.example.eyeguardmini.action.START"
        const val ACTION_STOP = "com.example.eyeguardmini.action.STOP"
        const val ACTION_FORCE_BREAK = "com.example.eyeguardmini.action.FORCE_BREAK"

        private const val CHANNEL_ID = "eyeguard_channel"
        private const val NOTIFICATION_ID = 1

        // Sekitar 0,3 detik @30fps sebelum layar diblokir
        private const val NEAR_FRAMES_REQUIRED = 8
        private const val FAR_FRAMES_REQUIRED = 12

        // Ulangi peringatan suara tiap 5 detik selama wajah masih terlalu dekat
        private const val WARNING_REPEAT_MS = 5000L
    }
}
