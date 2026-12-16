package com.example.eyeguardmini.ptt

/**
 * Codec IMA ADPCM 4-bit sederhana untuk suara PTT (8 kHz mono).
 *
 * Satu frame = 320 sampel (40 ms) -> 164 byte:
 *   [0..1] predictor awal (Int16, little-endian)
 *   [2]    indeks langkah awal (0..88)
 *   [3]    cadangan (0)
 *   [4..]  160 byte data, 2 sampel per byte (nibble bawah dulu)
 * Tiap frame membawa keadaan awalnya sendiri, jadi bisa didekode tanpa frame sebelumnya.
 * Bitrate ±33 kbps: hemat kuota, tanpa library native.
 */
object ImaAdpcm {
    const val SAMPLE_RATE = 8000
    const val FRAME_SAMPLES = 320
    const val HEADER_BYTES = 4
    const val FRAME_BYTES = HEADER_BYTES + FRAME_SAMPLES / 2

    private val INDEX_TABLE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)

    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230,
        253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963,
        1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327,
        3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442,
        11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794,
        32767
    )

    /** Keadaan encoder berlanjut antar-frame agar suara mulus. */
    class Encoder {
        private var predictor = 0
        private var index = 0

        fun encode(pcm: ShortArray): ByteArray {
            require(pcm.size == FRAME_SAMPLES)
            val out = ByteArray(FRAME_BYTES)
            out[0] = (predictor and 0xFF).toByte()
            out[1] = ((predictor shr 8) and 0xFF).toByte()
            out[2] = index.toByte()
            out[3] = 0
            var o = HEADER_BYTES
            var i = 0
            while (i < FRAME_SAMPLES) {
                val lo = encodeSample(pcm[i].toInt())
                val hi = encodeSample(pcm[i + 1].toInt())
                out[o++] = (lo or (hi shl 4)).toByte()
                i += 2
            }
            return out
        }

        private fun encodeSample(sample: Int): Int {
            val step = STEP_TABLE[index]
            var diff = sample - predictor
            var code = 0
            if (diff < 0) {
                code = 8
                diff = -diff
            }
            var delta = step shr 3
            if (diff >= step) { code = code or 4; diff -= step; delta += step }
            if (diff >= step shr 1) { code = code or 2; diff -= step shr 1; delta += step shr 1 }
            if (diff >= step shr 2) { code = code or 1; delta += step shr 2 }
            predictor = if (code and 8 != 0) predictor - delta else predictor + delta
            predictor = predictor.coerceIn(-32768, 32767)
            index = (index + INDEX_TABLE[code]).coerceIn(0, 88)
            return code
        }
    }

    /** Mendekode satu frame. Mengembalikan null jika ukuran frame tidak sesuai. */
    fun decode(frame: ByteArray): ShortArray? {
        if (frame.size != FRAME_BYTES) return null
        var predictor = ((frame[0].toInt() and 0xFF) or (frame[1].toInt() shl 8)).toShort().toInt()
        var index = (frame[2].toInt() and 0xFF).coerceIn(0, 88)
        val out = ShortArray(FRAME_SAMPLES)
        var s = 0
        for (b in HEADER_BYTES until FRAME_BYTES) {
            val v = frame[b].toInt() and 0xFF
            for (code in intArrayOf(v and 0x0F, v shr 4)) {
                val step = STEP_TABLE[index]
                var delta = step shr 3
                if (code and 4 != 0) delta += step
                if (code and 2 != 0) delta += step shr 1
                if (code and 1 != 0) delta += step shr 2
                predictor = if (code and 8 != 0) predictor - delta else predictor + delta
                predictor = predictor.coerceIn(-32768, 32767)
                index = (index + INDEX_TABLE[code]).coerceIn(0, 88)
                out[s++] = predictor.toShort()
            }
        }
        return out
    }
}
