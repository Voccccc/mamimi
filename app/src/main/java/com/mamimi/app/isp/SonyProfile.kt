package com.mamimi.app.isp

/** Interpreted SR2DataIFD parameters. See SONY_PROCESSING.md for evidence and limitations. */
class SonyProfile private constructor(val matrix: FloatArray, private val curve: FloatArray) {
    fun encode(linear: Float): Float = curve[(linear * 4095f + 0.5f).toInt().coerceIn(0, 4095)]

    companion object {
        internal fun decode(words: IntArray, x: IntArray, y: IntArray): SonyProfile? {
            if (words.size != 12 || x.size != 96 || y.size != 96) return null
            val m = FloatArray(9)
            for (row in 0..2) {
                var sum = 0
                if (words[row * 4 + 3] != 0) return null
                for (col in 0..2) {
                    val word = words[row * 4 + col]
                    if (word !in 0..32767) return null
                    val signed = if (word >= 16384) word - 32768 else word
                    if (signed !in -4096..4096) return null
                    sum += signed
                    m[row * 3 + col] = signed / 1024f
                }
                if (sum !in 1022..1026) return null
            }
            val lut = FloatArray(4096)
            var left = 0
            var low = 0
            for (k in x.indices) {
                val right = x[k]
                val high = y[k]
                if (right !in (left + 1)..4095 || high !in low..1023) return null
                for (i in left + 1..right) {
                    lut[i] = (low + (high - low) * (i - left).toFloat() / (right - left)) / 1023f
                }
                left = right
                low = high
            }
            return if (left == 4095 && low == 1023) SonyProfile(m, lut) else null
        }

        // Numeric metadata from CC0 raw.pixls.us #3221. All three curves also
        // match the independent rawsamples.ch R1 capture. Matrices vary by shot.
        private val knots = intArrayOf(
            8, 16, 24, 32, 40, 48, 56, 64, 72, 80, 88, 96,
            104, 112, 120, 128, 136, 144, 152, 160, 168, 176, 184, 192,
            200, 208, 216, 224, 232, 240, 248, 256, 272, 288, 304, 320,
            336, 352, 368, 384, 400, 416, 432, 448, 464, 480, 496, 512,
            544, 576, 608, 640, 672, 704, 736, 768, 800, 832, 864, 896,
            928, 960, 992, 1024, 1088, 1152, 1216, 1280, 1344, 1408, 1472, 1536,
            1600, 1664, 1728, 1792, 1856, 1920, 1984, 2048, 2176, 2304, 2432, 2560,
            2688, 2816, 2944, 3072, 3200, 3328, 3456, 3584, 3712, 3840, 3968, 4095
        )
        private val reference = mapOf(
            R1ColorMode.STANDARD to decode(
                intArrayOf(1557, 32167, 68, 0, 32695, 1275, 32590, 0, 32762, 32521, 1277, 0), knots,
                intArrayOf(
                    9, 19, 28, 37, 46, 56, 65, 74, 84, 93, 102, 112,
                    121, 130, 139, 149, 158, 167, 177, 186, 195, 205, 215, 225,
                    235, 245, 254, 263, 272, 280, 289, 297, 312, 327, 340, 354,
                    366, 378, 390, 401, 412, 423, 433, 442, 452, 461, 470, 479,
                    495, 511, 526, 540, 554, 567, 580, 592, 604, 615, 626, 636,
                    647, 656, 666, 675, 693, 710, 727, 742, 757, 771, 785, 798,
                    810, 823, 834, 846, 857, 867, 878, 888, 906, 921, 933, 944,
                    954, 962, 970, 977, 984, 990, 996, 1002, 1007, 1012, 1016, 1023
                )
            )!!,
            R1ColorMode.REAL to decode(
                intArrayOf(1094, 32660, 37, 0, 32686, 1313, 32561, 0, 5, 32496, 1291, 0), knots,
                intArrayOf(
                    13, 26, 39, 53, 66, 79, 92, 108, 122, 136, 149, 161,
                    172, 183, 193, 203, 212, 222, 230, 239, 247, 255, 263, 271,
                    278, 285, 292, 299, 306, 312, 319, 325, 337, 349, 360, 371,
                    382, 392, 402, 412, 421, 430, 439, 448, 456, 465, 473, 481,
                    497, 512, 526, 540, 554, 567, 580, 592, 604, 616, 627, 639,
                    650, 660, 671, 681, 701, 720, 739, 757, 774, 791, 807, 823,
                    838, 850, 861, 871, 880, 888, 896, 903, 916, 927, 937, 946,
                    955, 963, 970, 977, 983, 990, 995, 1001, 1006, 1011, 1016, 1023
                )
            )!!,
            R1ColorMode.VIVID to decode(
                intArrayOf(1702, 31905, 186, 0, 32614, 1421, 32525, 0, 89, 32361, 1341, 0), knots,
                intArrayOf(
                    2, 4, 7, 11, 18, 26, 35, 44, 53, 62, 72, 81,
                    90, 100, 109, 118, 127, 137, 146, 154, 163, 172, 181, 189,
                    198, 206, 214, 222, 230, 238, 246, 254, 269, 284, 299, 313,
                    327, 341, 354, 367, 380, 392, 404, 416, 428, 439, 450, 461,
                    482, 502, 522, 540, 558, 575, 592, 608, 623, 638, 652, 665,
                    678, 691, 703, 714, 736, 756, 775, 792, 808, 823, 836, 849,
                    860, 871, 881, 890, 898, 905, 912, 918, 929, 938, 945, 952,
                    958, 965, 971, 977, 983, 988, 994, 999, 1005, 1010, 1015, 1023
                )
            )!!
        )

        fun reference(mode: R1ColorMode): SonyProfile = reference.getValue(mode)
    }
}
