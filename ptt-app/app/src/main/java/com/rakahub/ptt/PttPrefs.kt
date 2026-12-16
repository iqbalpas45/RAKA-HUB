package com.rakahub.ptt

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri

/** Pengaturan Raka PTT. */
object PttPrefs {
    const val PREFS = "ptt"
    const val KEY_SERVER = "server_url"
    const val KEY_CODE = "family_code"
    const val KEY_NAME = "name"
    const val KEY_SKIN = "skin"
    const val KEY_VOLUME_PTT = "volume_ptt"
    const val KEY_PAUSED = "paused"        // room dijeda: kode tetap disimpan, koneksi dimatikan
    const val KEY_ROOMS = "rooms"          // daftar room yang pernah dimasuki (terbaru dulu), untuk pindah/masuk lagi

    const val SKIN_DOT = "dot"
    const val SKIN_DOODLE = "doodle"

    /** Alamat server bawaan, diisi saat build (variabel PTT_SERVER di GitHub). */
    val DEFAULT_SERVER: String get() = BuildConfig.PTT_SERVER

    /** Halaman undangan di GitHub Pages (membuka aplikasi atau menawarkan unduhan). */
    const val INVITE_PAGE = "https://iqbalpas45.github.io/RAKA-HUB/join.html"

    /** Huruf yang dipakai kode undangan (sama dengan server: tanpa 0/O dan 1/I/L). */
    private const val ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"
    const val CODE_LEN = 12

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
    fun inviteLink(code: String, server: String): String =
        "$INVITE_PAGE#app=ptt&c=${prettyCode(code)}&s=${Uri.encode(server)}"

    fun inviteText(code: String, server: String) =
        "Gabung walkie-talkie keluarga di Raka PTT.\nKode undangan: ${prettyCode(code)}\nKetuk: ${inviteLink(code, server)}"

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
    }
}
