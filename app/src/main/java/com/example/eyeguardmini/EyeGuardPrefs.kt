package com.example.eyeguardmini

/**
 * Kunci preferensi bersama antara MainActivity, widget dan DistanceCheckService.
 */
object EyeGuardPrefs {
    const val PREFS = "eyeguard"
    const val KEY_RUNNING = "running"
    const val KEY_DISTANCE_CM = "distance_cm"
    const val KEY_SOUND = "sound_enabled"
    const val KEY_AUTO_START = "auto_start"
    const val KEY_CHILD_NAME = "child_name"
    const val KEY_MEET_LINK = "meet_link"
    const val KEY_AUTO_JOIN = "auto_join_meet"

    const val KEY_PHOTO_URI = "photo_uri"
    const val KEY_VOICE_REC = "voice_rec_enabled"
    const val KEY_VOICE_REC_SCHEDULE = "voice_rec_schedule_enabled"

    const val KEY_SCHEDULE_HOURS = "schedule_hours"
    const val KEY_SCHEDULE_LAST = "schedule_last"
    const val DEFAULT_SCHEDULE_HOURS = 0
    const val MIN_SCHEDULE_HOURS = 1
    const val MAX_SCHEDULE_HOURS = 12

    const val VOICE_FILE_NAME = "parent_voice.m4a"
    const val VOICE_FILE_NAME_SCHEDULE = "parent_voice_schedule.m4a"
    const val KEY_VOICE_FILE = "voice_file_name"
    const val KEY_VOICE_FILE_SCHEDULE = "voice_file_schedule_name"

    const val KEY_BREAK_ENABLED = "break_enabled"
    const val KEY_BREAK_LIMIT_MIN = "break_limit_min"
    const val KEY_BREAK_MIN = "break_min"

    const val DEFAULT_BREAK_LIMIT_MIN = 60
    const val DEFAULT_BREAK_MIN = 5
    const val MIN_BREAK_LIMIT_MIN = 15
    const val MAX_BREAK_LIMIT_MIN = 120
    const val MIN_BREAK_MIN = 1
    const val MAX_BREAK_MIN = 15

    const val DEFAULT_CHILD_NAME = "Raka Jani"

    const val DEFAULT_DISTANCE_CM = 30
    const val MIN_DISTANCE_CM = 15
    const val MAX_DISTANCE_CM = 45

    /**
     * Perkiraan (lebar wajah / (2·tan(FOV/2))) dalam cm untuk kamera depan ponsel tipikal.
     * Rasio wajah terhadap lebar frame ≈ K_CM / jarak_cm.
     */
    const val K_CM = 11.0f

    /** Alamat pemeriksaan pembaruan (berkas JSON di halaman unduhan). */
    const val UPDATE_URL = "https://iqbalpas45.github.io/RAKA-HUB/version.json"

    fun ratioForDistanceCm(distanceCm: Int): Float = K_CM / distanceCm.toFloat()
}
