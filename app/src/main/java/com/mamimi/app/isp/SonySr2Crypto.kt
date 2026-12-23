package com.mamimi.app.isp

/**
 * Sony SR2SubIFD keystream decryption (the scheme used by the DSC-R1 and other Sony SR2 files).
 *
 * All 32-bit arithmetic wraps. The block is an array of big-endian u32 words; each word is XORed
 * with the next word of a 128-entry ring-buffer keystream. Only complete 4-byte words are touched.
 */
object SonySr2Crypto {

    private const val MULTIPLIER = 48828125
    private const val RING_MASK = 127

    /** Builds the 128-word pad from the 32-bit SR2SubIFD key. */
    fun keystreamPad(key: Int): IntArray {
        val pad = IntArray(128)
        var k = key
        for (i in 0 until 4) {
            // Long multiply truncated to 32 bits == (k * 48828125 + 1) mod 2^32.
            k = (k.toLong() * MULTIPLIER + 1L).toInt()
            pad[i] = k
        }
        pad[3] = (pad[3] shl 1) or ((pad[0] xor pad[2]) ushr 31)
        for (i in 4 until 127) {
            pad[i] = ((pad[i - 4] xor pad[i - 2]) shl 1) or ((pad[i - 3] xor pad[i - 1]) ushr 31)
        }
        return pad
    }

    /**
     * Decrypts source[offset, offset+length) into a fresh ByteArray. Trailing bytes beyond the last
     * complete 4-byte word are copied unchanged.
     */
    fun decrypt(source: ByteArray, offset: Int, length: Int, key: Int): ByteArray {
        if (offset < 0 || length < 0 || offset > source.size - length) {
            throw Sr2FormatException("Encrypted SR2 metadata block lies outside the file")
        }
        val pad = keystreamPad(key)
        val out = source.copyOfRange(offset, offset + length)
        val words = length / 4
        var p = 127
        for (w in 0 until words) {
            val slot = p and RING_MASK
            pad[slot] = pad[(p + 1) and RING_MASK] xor pad[(p + 65) and RING_MASK]
            val i = w * 4
            val word = (((out[i].toInt() and 0xFF) shl 24) or
                ((out[i + 1].toInt() and 0xFF) shl 16) or
                ((out[i + 2].toInt() and 0xFF) shl 8) or
                (out[i + 3].toInt() and 0xFF)) xor pad[slot]
            out[i] = (word ushr 24).toByte()
            out[i + 1] = (word ushr 16).toByte()
            out[i + 2] = (word ushr 8).toByte()
            out[i + 3] = word.toByte()
            p++
        }
        return out
    }
}
