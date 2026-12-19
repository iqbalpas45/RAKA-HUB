package com.rakahub.ptt

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri

/** Pengaturan Raka PTT. */
object PttPrefs {
    /** Fitur peta & lokasi. Sementara MATI sampai server relay siap; ubah ke true untuk menyalakan lagi. */
    const val MAP_ON = false

    const val PREFS = "ptt"
    const val KEY_SERVER = "server_url"
    const val KEY_CODE = "family_code"
    const val KEY_NAME = "name"
    const val KEY_SKIN = "skin"
    const val KEY_VOLUME_PTT = "volume_ptt"
    const val KEY_PAUSED = "paused"        // room dijeda: kode tetap disimpan, koneksi dimatikan
    const val KEY_ROOMS = "rooms"          // daftar room yang pernah dimasuki (terbaru dulu), untuk pindah/masuk lagi
    const val KEY_ROOM_NAMES = "room_names" // nama room per kode (JSON), hanya disimpan di HP ini
    const val ROOM_NAME_MAX = 24
    const val KEY_SECOND = "second_room"  // room kedua untuk tombol B di widget
    const val KEY_LOC_ROOMS = "loc_rooms"    // {kode: true/false} bagikan lokasi saat bicara
    const val KEY_LOC_ASKED = "loc_asked2"    // sudah pernah ditanya soal lokasi
    const val KEY_HANDS = "hands_mode"    // bebas tangan di HP ini: 0 mati, 1 balas otomatis, 2 VOX
    const val KEY_VOX_SENS = "vox_sens"   // kepekaan suara: 0 rendah, 1 sedang, 2 tinggi
    const val KEY_SLOT_B = "talk_slot_b"  // layar utama sedang di room B (tombol fisik ikut bicara ke B)
    const val KEY_PTT_KEY = "ptt_keycode" // tombol fisik tambahan untuk PTT (0 = tidak ada), selain volume bawah
    const val KEY_XCOVER = "xcover_ptt"   // terima tombol XCover/PTT Samsung (siaran Knox) sebagai tombol bicara
    const val KEYCODE_XCOVER = 1015       // kode tombol XCover/PTT di HP Samsung rugged
    const val HANDS_OFF = 0
    const val HANDS_REPLY = 1
    const val HANDS_VOX = 2
    const val KEY_USAGE = "server_usage"  // pemakaian bandwidth server bulan ini (dari server), untuk widget

    const val SKIN_DOT = "dot"
    const val SKIN_DOODLE = "doodle"

    /** Alamat server bawaan, diisi saat build (variabel PTT_SERVER di GitHub). */
    val DEFAULT_SERVER: String get() = BuildConfig.PTT_SERVER

    /** Halaman undangan di GitHub Pages (membuka aplikasi atau menawarkan unduhan). */
    const val INVITE_PAGE = "https://iqbalpas45.github.io/RAKA-HUB/join.html"

    /** Huruf yang dipakai kode undangan (sama dengan server: tanpa 0/O dan 1/I/L). */
    private const val ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"
    const val CODE_LEN = 12

    fun hands(p: SharedPreferences): Int = p.getInt(KEY_HANDS, HANDS_OFF).coerceIn(0, 2)
    fun voxSens(p: SharedPreferences): Int = p.getInt(KEY_VOX_SENS, 1).coerceIn(0, 2)

    fun get(ctx: Context): SharedPreferences = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun server(p: SharedPreferences) =
        p.getString(KEY_SERVER, null)?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_SERVER
    fun code(p: SharedPreferences) = normalizeCode(p.getString(KEY_CODE, "").orEmpty())
    fun name(p: SharedPreferences) = p.getString(KEY_NAME, "").orEmpty().trim()
    fun skin(p: SharedPreferences) = p.getString(KEY_SKIN, SKIN_DOODLE) ?: SKIN_DOODLE

    fun isServerValid(s: String) = s.startsWith("wss://") || s.startsWith("ws://")
    fun hasFamily(p: SharedPreferences) = isCodeValid(code(p))
    fun isComplete(p: SharedPreferences) = isServerValid(server(p)) && hasFamily(p) && name(p).isNotEmpty()

    /** "k7qm 4xrp-9tbw" -> "K7QM4XRP9TBW" */
    fun normalizeCode(raw: String) = raw.uppercase().filter { it.isLetterOrDigit() }

    fun isCodeValid(code: String) = code.length == CODE_LEN && code.all { it in ALPHABET }

    /** "K7QM4XRP9TBW" -> "K7QM-4XRP-9TBW" */
    fun prettyCode(code: String) = code.chunked(4).joinToString("-")

    /** wss://host -> https://host (untuk membuat room lewat HTTP). */
    fun httpBase(server: String) = server.trim().trimEnd('/')
        .replaceFirst("wss://", "https://").replaceFirst("ws://", "http://")

    /** Link undangan yang bisa dibagikan lewat WhatsApp dll. */
    fun inviteLink(code: String, server: String, room: String = ""): String =
        "$INVITE_PAGE#app=ptt&c=${prettyCode(code)}&s=${Uri.encode(server)}" +
            (if (room.isNotBlank()) "&n=${Uri.encode(room.trim())}" else "")

    fun inviteText(code: String, server: String, room: String = "") =
        "Gabung walkie-talkie keluarga di Raka PTT." +
            (if (room.isNotBlank()) "\nRoom: ${room.trim()}" else "") +
            "\nKode undangan: ${prettyCode(code)}\nKetuk: ${inviteLink(code, server, room)}"

    /** Room kedua (tombol B widget), "" bila tidak dipakai atau sama dengan room utama. */
    /** Pemakaian bandwidth server bulan ini. [estimate] = hitungan server sendiri, bukan angka resmi Render. */
    data class Usage(val used: Long, val limit: Long, val estimate: Boolean, val reset: Long)

    fun usage(p: SharedPreferences): Usage? {
        val raw = p.getString(KEY_USAGE, null) ?: return null
        return try {
            val j = org.json.JSONObject(raw)
            Usage(j.optLong("used"), j.optLong("limit"), j.optBoolean("est", true), j.optLong("reset"))
        } catch (e: Exception) { null }
    }

    fun setUsage(p: SharedPreferences, u: Usage) {
        val j = org.json.JSONObject().put("used", u.used).put("limit", u.limit).put("est", u.estimate).put("reset", u.reset)
        p.edit().putString(KEY_USAGE, j.toString()).apply()
    }

    /** Bagikan lokasi saat bicara di room ini? (bawaan: tidak, sampai pengguna menyalakan) */
    fun shareLoc(p: SharedPreferences, code: String): Boolean = if (!MAP_ON) false else try {
        org.json.JSONObject(p.getString(KEY_LOC_ROOMS, null) ?: "{}").optBoolean(code, true) // bawaan: dibagikan (bila izin lokasi ada)
    } catch (e: Exception) { false }

    fun setShareLoc(p: SharedPreferences, code: String, on: Boolean) {
        val j = try { org.json.JSONObject(p.getString(KEY_LOC_ROOMS, null) ?: "{}") } catch (e: Exception) { org.json.JSONObject() }
        p.edit().putString(KEY_LOC_ROOMS, j.put(code, on).toString()).apply()
    }

    fun second(p: SharedPreferences): String =
        normalizeCode(p.getString(KEY_SECOND, "").orEmpty()).takeIf { isCodeValid(it) && it != code(p) }.orEmpty()

    fun setSecond(p: SharedPreferences, code: String) {
        p.edit().putString(KEY_SECOND, normalizeCode(code)).apply()
    }

    // ---------- Nama room ----------

    private fun names(p: SharedPreferences): org.json.JSONObject =
        try { org.json.JSONObject(p.getString(KEY_ROOM_NAMES, "{}") ?: "{}") } catch (e: Exception) { org.json.JSONObject() }

    fun cleanRoomName(raw: String?) = raw.orEmpty().filter { it >= ' ' }.trim().take(ROOM_NAME_MAX)

    /** Nama yang diberikan untuk room ini, atau "" bila belum diberi nama. */
    fun roomName(p: SharedPreferences, code: String): String = cleanRoomName(names(p).optString(code, ""))

    /** Nama untuk ditampilkan: nama room, atau "Room XXXX" dari 4 huruf awal kode. */
    fun roomLabel(p: SharedPreferences, code: String): String =
        roomName(p, code).ifEmpty { "Room " + code.take(4) }

    fun setRoomName(p: SharedPreferences, code: String, name: String) {
        if (!isCodeValid(code)) return
        val n = names(p)
        val clean = cleanRoomName(name)
        if (clean.isEmpty()) n.remove(code) else n.put(code, clean)
        p.edit().putString(KEY_ROOM_NAMES, n.toString()).apply()
    }

    /** Pakai nama dari undangan hanya bila room ini belum diberi nama di HP ini. */
    fun suggestRoomName(p: SharedPreferences, code: String, name: String?) {
        if (roomName(p, code).isEmpty() && cleanRoomName(name).isNotEmpty()) setRoomName(p, code, name!!)
    }

    /** Room tersimpan, terbaru dulu (maks. 6). */
    fun rooms(p: SharedPreferences): List<String> =
        p.getString(KEY_ROOMS, "").orEmpty().split(",").map { normalizeCode(it) }.filter { isCodeValid(it) }.distinct()

    fun rememberRoom(p: SharedPreferences, code: String) {
        if (!isCodeValid(code)) return
        val list = (listOf(code) + rooms(p)).distinct().take(6)
        p.edit().putString(KEY_ROOMS, list.joinToString(",")).apply()
    }

    fun forgetRoom(p: SharedPreferences, code: String) {
        p.edit().putString(KEY_ROOMS, rooms(p).filter { it != code }.joinToString(",")).apply()
        setRoomName(p, code, "")
    }
}
