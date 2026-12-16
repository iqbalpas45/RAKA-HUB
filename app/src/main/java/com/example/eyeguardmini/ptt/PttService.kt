package com.example.eyeguardmini.ptt

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.eyeguardmini.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Keadaan PTT yang ditampilkan di layar. */
data class PttState(
    val running: Boolean = false,
    val connected: Boolean = false,
    val members: List<String> = emptyList(),
    val talker: String? = null,      // anggota lain yang sedang bicara
    val meTalking: Boolean = false,
    val waiting: Boolean = false,    // menunggu giliran dari server
    val message: String? = null      // pesan status/galat terakhir
)

/**
 * Foreground service PTT: menjaga koneksi WebSocket ke server relay, merekam saat tombol ditahan,
 * dan memutar suara anggota lain secara langsung (juga saat layar terkunci).
 * Terpisah dari DistanceCheckService, jadi perlindungan mata tetap berjalan sendiri.
 */
class PttService : Service() {

    companion object {
        const val ACTION_CONNECT = "com.example.eyeguardmini.ptt.CONNECT"
        const val ACTION_DISCONNECT = "com.example.eyeguardmini.ptt.DISCONNECT"
        private const val CHANNEL_ID = "ptt"
        private const val NOTIF_ID = 2207

        private val _state = MutableStateFlow(PttState())
        val state: StateFlow<PttState> = _state.asStateFlow()

        @Volatile private var instance: PttService? = null

        fun connect(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, PttService::class.java).setAction(ACTION_CONNECT))
        }

        fun disconnect(ctx: Context) {
            if (instance == null) return
            ctx.startService(Intent(ctx, PttService::class.java).setAction(ACTION_DISCONNECT))
        }

        /** Dipanggil saat tombol PTT ditekan. */
        fun pressTalk() = instance?.requestTalk()

        /** Dipanggil saat tombol PTT dilepas. */
        fun releaseTalk() = instance?.endTalk()
    }

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .pingInterval(45, TimeUnit.SECONDS) // hemat baterai: radio seluler tidak sering dibangunkan
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private var ws: WebSocket? = null
    private var userStopped = false
    private var retryDelayMs = 2000L
    private var wakeLock: PowerManager.WakeLock? = null
    private var tones: ToneGenerator? = null

    // Perekaman
    @Volatile private var wantTalk = false
    @Volatile private var recording = false
    private var recordThread: Thread? = null

    // Pemutaran
    private val playQueue = LinkedBlockingQueue<ShortArray>(200)
    @Volatile private var playing = true
    private var playThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        tones = try { ToneGenerator(AudioManager.STREAM_MUSIC, 70) } catch (e: Exception) { null }
        startPlayback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            shutdown()
            return START_NOT_STICKY
        }
        if (!goForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        userStopped = false
        _state.update { it.copy(running = true, message = getString(R.string.ptt_connecting)) }
        openSocket()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        shutdown()
        playing = false
        playThread?.interrupt()
        tones?.release()
        tones = null
        instance = null
        super.onDestroy()
    }

    // ---------- Foreground & notifikasi ----------

    private fun goForeground(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            _state.update { it.copy(message = getString(R.string.ptt_need_mic)) }
            return false
        }
        val type = when {
            Build.VERSION.SDK_INT >= 30 ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            else -> 0
        }
        return try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(getString(R.string.ptt_connecting)), type)
            true
        } catch (e: Exception) {
            // Android 14: layanan mikrofon hanya boleh dimulai saat aplikasi terbuka
            _state.update { it.copy(message = getString(R.string.ptt_start_failed)) }
            false
        }
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.ptt_channel_name), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 1, Intent(this, PttActivity::class.java), flags)
        val stop = PendingIntent.getService(
            this, 2, Intent(this, PttService::class.java).setAction(ACTION_DISCONNECT), flags
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.ptt_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.ptt_disconnect), stop)
            .build()
    }

    private fun notifyStatus(text: String) {
        if (!_state.value.running) return
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
        } catch (e: SecurityException) { /* izin notifikasi ditolak */ }
    }

    /**
     * Hemat baterai: CPU hanya ditahan bangun selama ada suara (bicara atau mendengar).
     * Saat menunggu, HP boleh tidur; paket masuk dari server tetap membangunkannya.
     */
    @Volatile private var receiving = false

    @Synchronized
    private fun audioAwake(on: Boolean) {
        if (on) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EyeGuardMini:ptt")
                .apply { setReferenceCounted(false) }.also { wakeLock = it }
            wl.acquire(10 * 60_000L) // batas aman 10 menit
        } else if (!recording && !receiving) {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    // ---------- WebSocket ----------

    private fun openSocket() {
        val p = PttPrefs.get(this)
        if (!PttPrefs.isComplete(p)) {
            _state.update { it.copy(message = getString(R.string.ptt_need_settings)) }
            shutdown()
            return
        }
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val base = PttPrefs.server(p).trimEnd('/')
        val url = "$base/?code=${enc(PttPrefs.code(p))}&name=${enc(PttPrefs.name(p))}"
        ws?.cancel()
        ws = try {
            http.newWebSocket(Request.Builder().url(url).build(), listener)
        } catch (e: IllegalArgumentException) {
            _state.update { it.copy(message = getString(R.string.ptt_bad_url)) }
            shutdown()
            null
        }
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== ws) return
            retryDelayMs = 2000L
            _state.update { it.copy(connected = true, message = null) }
            notifyStatus(getString(R.string.ptt_connected))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== ws) return
            val m = try { JSONObject(text) } catch (e: Exception) { return }
            when (m.optString("t")) {
                "members" -> {
                    val arr = m.optJSONArray("names")
                    val names = (0 until (arr?.length() ?: 0)).map { arr!!.optString(it) }
                    _state.update { it.copy(members = names) }
                }
                "talk" -> {
                    val name = m.optString("name")
                    beep(ToneGenerator.TONE_PROP_BEEP)
                    _state.update { it.copy(talker = name) }
                    notifyStatus(getString(R.string.ptt_someone_talking, name))
                }
                "idle" -> {
                    if (_state.value.talker != null) beep(ToneGenerator.TONE_PROP_ACK)
                    _state.update { it.copy(talker = null) }
                    notifyStatus(getString(R.string.ptt_connected))
                }
                "granted" -> {
                    if (wantTalk) startRecording() else sendJson("end")
                    _state.update { it.copy(waiting = false) }
                }
                "busy" -> {
                    wantTalk = false
                    beep(ToneGenerator.TONE_PROP_NACK)
                    _state.update {
                        it.copy(waiting = false, message = getString(R.string.ptt_busy, m.optString("name")))
                    }
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (webSocket !== ws) return
            val pcm = ImaAdpcm.decode(bytes.toByteArray()) ?: return
            if (!playQueue.offer(pcm)) { playQueue.poll(); playQueue.offer(pcm) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            onDropped(webSocket, code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = onDropped(webSocket, code, reason)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            onDropped(webSocket, -1, t.message ?: "")
    }

    private fun onDropped(socket: WebSocket, code: Int, reason: String) {
        if (socket !== ws) return
        ws = null
        stopRecording(sendEnd = false)
        _state.update { it.copy(connected = false, talker = null, members = emptyList(), waiting = false) }
        if (userStopped) return
        if (code in 4000..4999) {
            // Ditolak server (kode undangan tidak valid/dicabut/terlalu banyak percobaan): jangan coba lagi
            val msg = when (code) {
                4004 -> getString(R.string.ptt_code_invalid)
                4003 -> getString(R.string.ptt_code_revoked)
                4029 -> getString(R.string.ptt_too_many)
                else -> getString(R.string.ptt_rejected, reason)
            }
            _state.update { it.copy(message = msg) }
            main.post { shutdown() }
            return
        }
        val delay = retryDelayMs
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(60_000L)
        _state.update { it.copy(message = getString(R.string.ptt_reconnecting, (delay / 1000).toInt())) }
        notifyStatus(getString(R.string.ptt_no_signal))
        main.postDelayed({ if (!userStopped && ws == null) openSocket() }, delay)
    }

    private fun sendJson(type: String) {
        ws?.send(JSONObject().put("t", type).toString())
    }

    private fun shutdown() {
        userStopped = true
        main.removeCallbacksAndMessages(null)
        stopRecording(sendEnd = true)
        ws?.close(1000, null)
        ws = null
        playQueue.clear()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        // Simpan pesan galat (mis. kunci salah) agar tetap terlihat; buang pesan biasa
        val connecting = getString(R.string.ptt_connecting)
        _state.update { old ->
            PttState(message = old.message.takeIf { !old.connected && it != connecting })
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------- Bicara (rekam & kirim) ----------

    private fun requestTalk() {
        val s = _state.value
        if (!s.connected) {
            beep(ToneGenerator.TONE_PROP_NACK)
            _state.update { it.copy(message = getString(R.string.ptt_not_connected)) }
            return
        }
        if (s.talker != null) {
            beep(ToneGenerator.TONE_PROP_NACK)
            _state.update { it.copy(message = getString(R.string.ptt_busy, s.talker)) }
            return
        }
        if (wantTalk) return
        wantTalk = true
        _state.update { it.copy(waiting = true, message = null) }
        sendJson("start")
    }

    private fun endTalk() {
        if (!wantTalk) return
        wantTalk = false
        if (recording) stopRecording(sendEnd = true)
        // Jika dilepas sebelum "granted", balasan "granted" nanti akan langsung dijawab "end"
    }

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        if (recording) return
        recording = true
        audioAwake(true)
        beep(ToneGenerator.TONE_PROP_BEEP)
        _state.update { it.copy(meTalking = true) }
        notifyStatus(getString(R.string.ptt_you_talking))
        recordThread = Thread({
            val minBuf = AudioRecord.getMinBufferSize(
                ImaAdpcm.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, // peredam gema & bising bawaan HP
                    ImaAdpcm.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, ImaAdpcm.FRAME_SAMPLES * 2 * 4)
                )
            } catch (e: Exception) { null }
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                rec?.release()
                _state.update { it.copy(message = getString(R.string.ptt_mic_error)) }
                main.post { endTalkAfterError() }
                return@Thread
            }
            val enc = ImaAdpcm.Encoder()
            val frame = ShortArray(ImaAdpcm.FRAME_SAMPLES)
            rec.startRecording()
            try {
                while (recording) {
                    var got = 0
                    while (got < frame.size && recording) {
                        val n = rec.read(frame, got, frame.size - got)
                        if (n <= 0) break
                        got += n
                    }
                    if (got < frame.size) break
                    ws?.send(enc.encode(frame).toByteString())
                }
            } finally {
                rec.stop()
                rec.release()
            }
        }, "ptt-record").also { it.start() }
    }

    private fun endTalkAfterError() {
        wantTalk = false
        stopRecording(sendEnd = true)
    }

    private fun stopRecording(sendEnd: Boolean) {
        val was = recording
        recording = false
        recordThread?.join(300)
        recordThread = null
        if (was) {
            if (sendEnd) sendJson("end")
            beep(ToneGenerator.TONE_PROP_ACK)
        }
        _state.update { it.copy(meTalking = false, waiting = false) }
        audioAwake(false)
        if (was) notifyStatus(getString(if (_state.value.connected) R.string.ptt_connected else R.string.ptt_no_signal))
    }

    // ---------- Putar suara masuk ----------

    private fun startPlayback() {
        playThread = Thread({
            val minBuf = AudioTrack.getMinBufferSize(
                ImaAdpcm.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA) // keluar lewat speaker, ikut volume media
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(ImaAdpcm.SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, ImaAdpcm.FRAME_SAMPLES * 2 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            var idle = true
            var quietPolls = 0
            try {
                while (playing) {
                    // Saat sepi tunggu lebih lama agar CPU tidak sering bangun
                    val pcm = playQueue.poll(if (idle) 2000L else 200L, TimeUnit.MILLISECONDS)
                    if (pcm == null) {
                        // Sepi ±1 detik: matikan pemutar (DSP audio ikut tidur) dan lepas CPU
                        if (!idle && ++quietPolls >= 5) {
                            idle = true
                            track.pause(); track.flush()
                            receiving = false
                            audioAwake(false)
                        }
                        continue
                    }
                    quietPolls = 0
                    if (idle) {
                        receiving = true
                        audioAwake(true)
                        track.play()
                        // Tampung sedikit dulu agar suara tidak patah-patah di sinyal seluler
                        Thread.sleep(120)
                        idle = false
                    }
                    track.write(pcm, 0, pcm.size)
                }
            } catch (e: InterruptedException) {
                // layanan berhenti
            } finally {
                track.stop()
                track.release()
            }
        }, "ptt-play").also { it.start() }
    }

    private fun beep(tone: Int) {
        try { tones?.startTone(tone, 120) } catch (e: Exception) { }
    }
}
