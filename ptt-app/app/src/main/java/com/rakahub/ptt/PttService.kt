package com.rakahub.ptt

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
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Keadaan satu room yang ditampilkan di layar. */
data class PttState(
    val running: Boolean = false,
    val connected: Boolean = false,
    val members: List<String> = emptyList(),
    val talker: String? = null,      // anggota lain yang sedang bicara
    val meTalking: Boolean = false,
    val waiting: Boolean = false,    // menunggu giliran dari server
    val message: String? = null,     // pesan status/galat terakhir
    val code: String = "",           // kode room ini
    val locs: Map<String, PttGeo.Loc> = emptyMap() // posisi terakhir anggota lain (bila dibagikan)
)

/**
 * Layanan PTT Raka PTT: tersambung ke room utama dan (bila dipilih) satu room kedua sekaligus,
 * jadi widget bisa bicara ke room A atau B tanpa pindah room.
 * Suara dari dua room tidak ditumpuk: room yang bicara duluan diputar, yang lain ditampung lalu diputar setelahnya.
 */
class PttService : Service() {

    companion object {
        const val ACTION_CONNECT = "com.rakahub.ptt.CONNECT"
        const val ACTION_DISCONNECT = "com.rakahub.ptt.DISCONNECT"
        private const val CHANNEL_ID = "ptt"
        private const val NOTIF_ID = 2207

        private val _state = MutableStateFlow(PttState())
        /** Room utama (room yang sedang dibuka di aplikasi). */
        val state: StateFlow<PttState> = _state.asStateFlow()

        private val _second = MutableStateFlow(PttState())
        /** Room kedua (tombol B di widget). running = false bila tidak dipakai. */
        val second: StateFlow<PttState> = _second.asStateFlow()

        private const val REPLY_WINDOW_MS = 12_000L
        private const val VOX_HANG_MS = 1_500L   // diam 1,5 detik = selesai bicara
        private const val VOX_MAX_MS = 45_000L
        @Volatile private var instance: PttService? = null

        fun connect(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, PttService::class.java).setAction(ACTION_CONNECT))
        }

        fun disconnect(ctx: Context) {
            if (instance == null) return
            ctx.startService(Intent(ctx, PttService::class.java).setAction(ACTION_DISCONNECT))
        }

        /** Tombol PTT ditekan: bicara ke room utama. */
        fun pressTalk() = instance?.let { it.requestTalk(it.primary) }

        /** Tombol B ditekan: bicara ke room kedua. */
        fun pressTalkSecond() = instance?.let { it.requestTalk(it.secondary) }

        /** Tombol PTT dilepas (room mana pun). */
        fun releaseTalk() = instance?.endTalk()

        /** Room kedua diganti di pengaturan: sambungkan/putuskan tanpa mengganggu room utama. */
        fun refreshSecond() { instance?.let { s -> s.main.post { s.syncSecond() } } }

        /** Pengaturan bebas tangan berubah: nyalakan/matikan pendengar suara. */
        fun refreshHands() { instance?.let { s -> s.main.post { s.updateVox(); s.notifyStatus(s.idleStatus()) } } }
    }

    /** Satu sambungan WebSocket ke satu room. */
    private inner class Link(val code: String, val flow: MutableStateFlow<PttState>, val isPrimary: Boolean) {
        @Volatile var ws: WebSocket? = null
        @Volatile var closed = false
        var retryDelayMs = 2000L
        val queue = LinkedBlockingQueue<ShortArray>(1600)   // ±64 detik suara tertampung
        @Volatile var lastAudioAt = 0L
        val listener = LinkListener(this)
        val label get() = PttPrefs.roomLabel(PttPrefs.get(this@PttService), code)
    }

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .pingInterval(45, TimeUnit.SECONDS) // hemat baterai: radio seluler tidak sering dibangunkan
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    @Volatile private var primary: Link? = null
    @Volatile private var secondary: Link? = null
    private var userStopped = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var tones: ToneGenerator? = null

    // Perekaman
    @Volatile private var wantTalk = false
    @Volatile private var recording = false
    @Volatile private var talkLink: Link? = null
    private var recordThread: Thread? = null

    // Pemutaran
    private val audioSignal = Semaphore(0)
    @Volatile private var playing = true
    private var playThread: Thread? = null

    private fun links() = listOfNotNull(primary, secondary)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        tones = try { ToneGenerator(AudioManager.STREAM_MUSIC, 70) } catch (e: Exception) { null }
        startPlayback()
        // Tombol XCover/PTT Samsung juga saat layar mati / aplikasi di belakang
        try {
            androidx.core.content.ContextCompat.registerReceiver(this, hardKeys,
                android.content.IntentFilter(HardKeyReceiver.ACTION), androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        } catch (e: Exception) { }
    }

    private val hardKeys = HardKeyReceiver()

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
        val p = PttPrefs.get(this)
        if (!PttPrefs.isComplete(p)) {
            _state.update { it.copy(message = getString(R.string.ptt_need_settings)) }
            shutdown()
            return START_NOT_STICKY
        }
        val code = PttPrefs.code(p)
        if (primary?.code != code || primary?.ws == null) {
            primary?.let { closeLink(it) }
            primary = Link(code, _state, true)
            _state.value = PttState(running = true, message = getString(R.string.ptt_connecting), code = code)
            openSocket(primary!!)
        }
        syncSecond()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { unregisterReceiver(hardKeys) } catch (e: Exception) { }
        shutdown()
        playing = false
        playThread?.interrupt()
        tones?.release()
        tones = null
        instance = null
        super.onDestroy()
    }

    /** Samakan sambungan room kedua dengan pilihan di pengaturan. */
    private fun syncSecond() {
        if (userStopped || primary == null) return
        val want = PttPrefs.second(PttPrefs.get(this))
        val cur = secondary
        if (cur?.code == want) return
        if (cur != null) {
            closeLink(cur)
            secondary = null
            _second.value = PttState()
        }
        if (want.isNotEmpty()) {
            val l = Link(want, _second, false)
            secondary = l
            _second.value = PttState(running = true, message = getString(R.string.ptt_connecting), code = want)
            openSocket(l)
        }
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
        // Lokasi saat bicara (juga dari widget saat layar mati) perlu jenis layanan "location".
        // Bila Android menolaknya, ulangi tanpa lokasi agar PTT tetap jalan.
        val withLoc = if (PttPrefs.MAP_ON && Build.VERSION.SDK_INT >= 29 && PttGeo.hasPermission(this))
            type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else type
        return try {
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(getString(R.string.ptt_connecting)), withLoc)
            } catch (e: Exception) {
                if (withLoc == type) throw e
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(getString(R.string.ptt_connecting)), type)
            }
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
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), flags)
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

    /** Teks notifikasi saat tenang: status room utama (+ room kedua bila ada). */
    private fun idleStatus(): String {
        val a = _state.value
        val hands = when (PttPrefs.hands(PttPrefs.get(this))) {
            PttPrefs.HANDS_VOX -> " · 🎙 bebas tangan"
            PttPrefs.HANDS_REPLY -> " · 🎙 balas otomatis"
            else -> ""
        }
        val base = getString(if (a.connected) R.string.ptt_connected else R.string.ptt_no_signal) + hands
        val b = secondary ?: return base
        return "$base · ${b.label}: " + if (_second.value.connected) "aktif" else "menyambung"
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
            val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RakaPTT:ptt")
                .apply { setReferenceCounted(false) }.also { wakeLock = it }
            wl.acquire(10 * 60_000L) // batas aman 10 menit
        } else if (!recording && !receiving && !voxRunning) {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    // ---------- WebSocket ----------

    private fun openSocket(link: Link) {
        val p = PttPrefs.get(this)
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val base = PttPrefs.server(p).trimEnd('/')
        val url = "$base/?code=${enc(link.code)}&name=${enc(PttPrefs.name(p))}"
        link.ws?.cancel()
        link.ws = try {
            http.newWebSocket(Request.Builder().url(url).build(), link.listener)
        } catch (e: IllegalArgumentException) {
            link.flow.update { it.copy(message = getString(R.string.ptt_bad_url)) }
            if (link.isPrimary) shutdown()
            null
        }
    }

    private fun closeLink(link: Link) {
        link.closed = true
        if (talkLink === link) stopRecording(sendEnd = true)
        link.ws?.close(1000, null)
        link.ws = null
        link.queue.clear()
    }

    private inner class LinkListener(val link: Link) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== link.ws) return
            link.retryDelayMs = 2000L
            link.flow.update { it.copy(connected = true, message = null) }
            notifyStatus(idleStatus())
            if (link.isPrimary) main.post { updateVox() }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== link.ws) return
            val m = try { JSONObject(text) } catch (e: Exception) { return }
            when (m.optString("t")) {
                "members" -> {
                    val arr = m.optJSONArray("names")
                    val names = (0 until (arr?.length() ?: 0)).map { arr!!.optString(it) }
                    link.flow.update { st -> st.copy(members = names, locs = st.locs.filterKeys { it in names }) }
                }
                "talk" -> {
                    val name = m.optString("name")
                    beep(ToneGenerator.TONE_PROP_BEEP)
                    link.flow.update { it.copy(talker = name) }
                    main.post { redrawMap() }
                    val who = if (link.isPrimary && secondary == null) name else "$name (${link.label})"
                    notifyStatus(getString(R.string.ptt_someone_talking, who))
                }
                "idle" -> {
                    val someone = link.flow.value.talker != null
                    if (someone && link.isPrimary &&
                        PttPrefs.hands(PttPrefs.get(this@PttService)) == PttPrefs.HANDS_REPLY) {
                        // Balas otomatis: mikrofon siap ±12 detik setelah orang lain selesai bicara
                        replyUntil = System.currentTimeMillis() + REPLY_WINDOW_MS
                        main.post { updateVox() }
                        main.postDelayed({ updateVox() }, REPLY_WINDOW_MS + 200)
                    }
                    if (someone) beep(ToneGenerator.TONE_PROP_ACK)
                    link.flow.update { it.copy(talker = null) }
                    notifyStatus(idleStatus())
                }
                "granted" -> {
                    if (wantTalk && talkLink === link) startRecording() else sendJson(link, "end")
                    link.flow.update { it.copy(waiting = false) }
                }
                "loc" -> {
                    val name = m.optString("name")
                    val lat = m.optDouble("lat"); val lon = m.optDouble("lon")
                    if (PttPrefs.MAP_ON && name.isNotEmpty() && !lat.isNaN() && !lon.isNaN()) {
                        val l = PttGeo.Loc(lat, lon, m.optInt("acc"), m.optLong("ts", System.currentTimeMillis()))
                        link.flow.update { it.copy(locs = it.locs + (name to l)) }
                        main.post { redrawMap() }
                    }
                }
                "usage" -> {
                    val u = PttPrefs.Usage(m.optLong("used"), m.optLong("limit"),
                        m.optString("src") != "render", m.optLong("reset"))
                    PttPrefs.setUsage(PttPrefs.get(this@PttService), u)
                    main.post { PttWidget.refresh(this@PttService) }
                }
                "busy" -> {
                    if (talkLink === link) { wantTalk = false; talkLink = null; voxDriven = false }
                    beep(ToneGenerator.TONE_PROP_NACK)
                    link.flow.update {
                        it.copy(waiting = false, message = getString(R.string.ptt_busy, m.optString("name")))
                    }
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (webSocket !== link.ws) return
            val pcm = ImaAdpcm.decode(bytes.toByteArray()) ?: return
            if (!link.queue.offer(pcm)) { link.queue.poll(); link.queue.offer(pcm) }
            link.lastAudioAt = System.currentTimeMillis()
            audioSignal.release()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            onDropped(link, webSocket, code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = onDropped(link, webSocket, code, reason)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            onDropped(link, webSocket, -1, t.message ?: "")
    }

    private fun onDropped(link: Link, socket: WebSocket, code: Int, reason: String) {
        if (socket !== link.ws) return
        link.ws = null
        if (talkLink === link) { wantTalk = false; stopRecording(sendEnd = false) }
        link.flow.update { it.copy(connected = false, talker = null, members = emptyList(), waiting = false) }
        if (link.isPrimary) main.post { updateVox() }
        if (userStopped || link.closed) return
        if (code in 4000..4999) {
            // Ditolak server (kode undangan tidak valid/dicabut/terlalu banyak percobaan): jangan coba lagi
            val msg = when (code) {
                4004 -> getString(R.string.ptt_code_invalid)
                4003 -> getString(R.string.ptt_code_revoked)
                4029 -> getString(R.string.ptt_too_many)
                else -> getString(R.string.ptt_rejected, reason)
            }
            link.flow.update { it.copy(message = msg) }
            if (link.isPrimary) main.post { shutdown() } else link.closed = true
            return
        }
        val delay = link.retryDelayMs
        link.retryDelayMs = (link.retryDelayMs * 2).coerceAtMost(60_000L)
        link.flow.update { it.copy(message = getString(R.string.ptt_reconnecting, (delay / 1000).toInt())) }
        notifyStatus(getString(R.string.ptt_no_signal))
        main.postDelayed({ if (!userStopped && !link.closed && link.ws == null) openSocket(link) }, delay)
    }

    private fun sendJson(link: Link?, type: String) {
        link?.ws?.send(JSONObject().put("t", type).toString())
    }

    private fun shutdown() {
        userStopped = true
        main.removeCallbacksAndMessages(null)
        wantTalk = false
        stopRecording(sendEnd = true)
        stopVox()
        links().forEach { closeLink(it) }
        val prevPrimary = _state.value
        primary = null
        secondary = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        // Simpan pesan galat (mis. kunci salah) agar tetap terlihat; buang pesan biasa
        val connecting = getString(R.string.ptt_connecting)
        _state.value = PttState(message = prevPrimary.message.takeIf { !prevPrimary.connected && it != connecting })
        _second.value = PttState()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------- Bicara (rekam & kirim) ----------

    private fun requestTalk(link: Link?) {
        if (link == null) { beep(ToneGenerator.TONE_PROP_NACK); return }
        val s = link.flow.value
        if (!s.connected) {
            beep(ToneGenerator.TONE_PROP_NACK)
            link.flow.update { it.copy(message = getString(R.string.ptt_not_connected)) }
            return
        }
        if (s.talker != null) {
            beep(ToneGenerator.TONE_PROP_NACK)
            link.flow.update { it.copy(message = getString(R.string.ptt_busy, s.talker)) }
            return
        }
        if (wantTalk) return
        wantTalk = true
        talkLink = link
        link.flow.update { it.copy(waiting = true, message = null) }
        sendJson(link, "start")
        if (PttPrefs.shareLoc(PttPrefs.get(this), link.code)) {
            PttGeo.fetch(this) { l ->
                link.ws?.send(JSONObject().put("t", "loc").put("lat", l.lat).put("lon", l.lon).put("acc", l.acc).toString())
                redrawMap()
            }
        }
    }

    /** Gambar ulang minimap (widget, layar bicara, popup) dari posisi anggota kedua room. */
    private fun redrawMap() {
        if (!PttPrefs.MAP_ON) return
        val a = _state.value
        val b = _second.value
        val others = b.locs + a.locs
        if (others.isEmpty() && PttGeo.me.value == null) return
        val talker = a.talker ?: b.talker
        val focus = talker?.takeIf { it in others } ?: others.maxByOrNull { it.value.ts }?.key
        MiniMap.update(this, MiniMap.Snapshot(PttGeo.me.value, others, focus)) { PttWidget.refresh(this) }
    }

    private fun endTalk() {
        if (!wantTalk) return
        wantTalk = false
        if (recording) stopRecording(sendEnd = true)
        else talkLink?.flow?.update { it.copy(waiting = false) }
        // Jika dilepas sebelum "granted", balasan "granted" nanti akan langsung dijawab "end"
    }

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        if (recording) return
        val link = talkLink ?: return
        recording = true
        audioAwake(true)
        beep(ToneGenerator.TONE_PROP_BEEP)
        link.flow.update { it.copy(meTalking = true) }
        notifyStatus(getString(R.string.ptt_you_talking))
        // Dibuka oleh suara (VOX): pendengar VOX yang mengirim suaranya, mikrofon tidak dibuka dua kali
        if (voxDriven && voxRunning) return
        voxDriven = false
        if (voxRunning) stopVox() // bicara manual: lepas mikrofon dari pendengar VOX dulu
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
                link.flow.update { it.copy(message = getString(R.string.ptt_mic_error)) }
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
                    link.ws?.send(enc.encode(frame).toByteString())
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
        val link = talkLink
        recording = false
        recordThread?.join(300)
        recordThread = null
        if (was) {
            if (sendEnd) sendJson(link, "end")
            beep(ToneGenerator.TONE_PROP_ACK)
        }
        link?.flow?.update { it.copy(meTalking = false, waiting = false) }
        if (!wantTalk) talkLink = null
        audioAwake(false)
        audioSignal.release() // suara yang tertampung selama bicara boleh diputar
        if (was) notifyStatus(idleStatus())
        if (!wantTalk) {
            if (voxDriven) replyUntil = 0L // balas otomatis: satu balasan per giliran
            voxDriven = false
            main.post { updateVox() }
        }
    }

    // ---------- Bebas tangan: VOX & balas otomatis (hanya bila diizinkan di HP ini) ----------

    @Volatile private var voxRunning = false
    @Volatile private var voxDriven = false      // giliran bicara ini dibuka oleh suara
    @Volatile private var replyUntil = 0L        // batas jendela balas otomatis
    @Volatile private var voxQuietUntil = 0L     // jeda setelah suara masuk (agar gema speaker tidak memicu)
    private var voxThread: Thread? = null

    private fun voxWanted(): Boolean {
        if (voxDriven) return true
        val p = primary ?: return false
        if (userStopped || !p.flow.value.connected) return false
        if (wantTalk) return false
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) return false
        return when (PttPrefs.hands(PttPrefs.get(this))) {
            PttPrefs.HANDS_VOX -> true
            PttPrefs.HANDS_REPLY -> System.currentTimeMillis() < replyUntil
            else -> false
        }
    }

    /** Dipanggil di thread utama: sesuaikan pendengar VOX dengan pengaturan & keadaan. */
    fun updateVox() {
        val want = voxWanted()
        if (want && !voxRunning) startVox() else if (!want && voxRunning) stopVox()
    }

    private fun startVox() {
        voxRunning = true
        audioAwake(true)
        val thr = when (PttPrefs.voxSens(PttPrefs.get(this))) { 0 -> 2200.0; 2 -> 550.0; else -> 1100.0 }
        voxThread = Thread({ voxLoop(thr) }, "ptt-vox").also { it.start() }
    }

    private fun stopVox() {
        if (!voxRunning && voxThread == null) return
        voxRunning = false
        val t = voxThread
        voxThread = null
        if (t != null && t !== Thread.currentThread()) t.join(500)
        audioAwake(false)
    }

    /** Suara cukup keras terdeteksi: minta giliran bicara ke room utama. */
    private fun voxTrigger() {
        if (!voxRunning || wantTalk) return
        val link = primary ?: return
        val st = link.flow.value
        if (!st.connected || st.talker != null) return
        voxDriven = true
        requestTalk(link)
        if (!wantTalk) { voxDriven = false; return }
        // Bila server tidak menjawab, batalkan
        main.postDelayed({ if (voxDriven && !recording) { voxDriven = false; endTalk(); updateVox() } }, 3000)
    }

    /** Hening cukup lama (atau terlalu lama bicara): lepas giliran. */
    private fun voxRelease() {
        if (voxDriven && wantTalk) endTalk()
    }

    @SuppressLint("MissingPermission")
    private fun voxLoop(threshold: Double) {
        val minBuf = AudioRecord.getMinBufferSize(
            ImaAdpcm.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                ImaAdpcm.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, ImaAdpcm.FRAME_SAMPLES * 2 * 4)
            )
        } catch (e: Exception) { null }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            voxRunning = false
            main.post { audioAwake(false) }
            return
        }
        val frameMs = 1000L * ImaAdpcm.FRAME_SAMPLES / ImaAdpcm.SAMPLE_RATE
        val preMax = (400 / frameMs).toInt().coerceAtLeast(2)   // ±0,4 detik suara sebelum terpicu ikut dikirim
        val pre = ArrayDeque<ShortArray>()
        var loud = 0
        var enc: ImaAdpcm.Encoder? = null
        var started = 0L
        var lastVoice = 0L
        var ending = false
        var lastWake = System.currentTimeMillis()
        rec.startRecording()
        try {
            while (voxRunning) {
                val frame = ShortArray(ImaAdpcm.FRAME_SAMPLES)
                var got = 0
                while (got < frame.size && voxRunning) {
                    val n = rec.read(frame, got, frame.size - got)
                    if (n <= 0) break
                    got += n
                }
                if (got < frame.size) break
                val now = System.currentTimeMillis()
                if (now - lastWake > 300_000L) { lastWake = now; main.post { audioAwake(true) } }
                var sum = 0.0
                for (v in frame) sum += v.toDouble() * v
                val voice = Math.sqrt(sum / frame.size) > threshold

                if (voxDriven && recording) {
                    // Sedang mengirim: suara + 0,4 detik sebelumnya
                    val link = talkLink
                    val e = enc ?: ImaAdpcm.Encoder().also { ne ->
                        enc = ne; started = now; lastVoice = now; ending = false
                        while (pre.isNotEmpty()) link?.ws?.send(ne.encode(pre.removeFirst()).toByteString())
                    }
                    if (!ending) {
                        link?.ws?.send(e.encode(frame).toByteString())
                        if (voice) lastVoice = now
                        if (now - lastVoice > VOX_HANG_MS || now - started > VOX_MAX_MS) {
                            ending = true
                            main.post { voxRelease() }
                        }
                    }
                    continue
                }
                enc = null
                pre.addLast(frame)
                while (pre.size > preMax) pre.removeFirst()
                if (voxDriven) continue // menunggu izin bicara dari server
                val st = primary?.flow?.value
                val canTrigger = !wantTalk && !receiving && now > voxQuietUntil &&
                    st != null && st.connected && st.talker == null && !st.waiting
                loud = if (voice && canTrigger) loud + 1 else 0
                if (loud >= 2) {
                    loud = 0
                    voxQuietUntil = now + 1000
                    main.post { voxTrigger() }
                }
            }
        } finally {
            try { rec.stop() } catch (e: Exception) { }
            rec.release()
        }
    }

    // ---------- Putar suara masuk ----------

    /**
     * Pilih room yang suaranya diputar. Room yang sedang diputar dipertahankan selama
     * orangnya masih bicara; suara room lain menunggu di antriannya sendiri.
     */
    private fun pickSource(cur: Link?): Link? {
        if (cur != null && !cur.closed) {
            if (cur.queue.isNotEmpty()) return cur
            val stillTalking = cur.flow.value.talker != null &&
                System.currentTimeMillis() - cur.lastAudioAt < 1500
            if (stillTalking) return null
        }
        return links().firstOrNull { it.queue.isNotEmpty() }
    }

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
            var cur: Link? = null
            fun goIdle() {
                idle = true
                track.pause(); track.flush()
                receiving = false
                voxQuietUntil = System.currentTimeMillis() + 700
                audioAwake(false)
            }
            try {
                while (playing) {
                    // Selama kita sendiri bicara, suara masuk ditampung dulu (tidak masuk ke mikrofon)
                    if (recording) {
                        if (!idle) goIdle()
                        audioSignal.tryAcquire(300, TimeUnit.MILLISECONDS)
                        continue
                    }
                    val src = pickSource(cur)
                    val pcm = src?.queue?.poll()
                    if (pcm == null) {
                        // Saat sepi tunggu lebih lama agar CPU tidak sering bangun
                        audioSignal.tryAcquire(if (idle) 2000L else 200L, TimeUnit.MILLISECONDS)
                        audioSignal.drainPermits()
                        // Sepi ±1 detik: matikan pemutar (DSP audio ikut tidur) dan lepas CPU
                        if (!idle && ++quietPolls >= 5) goIdle()
                        continue
                    }
                    cur = src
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
