package com.mamimi.app.dng

enum class RawContainer { DNG, SR2 }

/**
 * Routes imported files to the DNG or Sony SR2 parser by content signature first (DNGVersion tag
 * 0xc612; DSC-R1 model + SR2Private tag 0xc634), then by file extension (.dng / .sr2). Everything
 * else, including .srw and other vendor RAW wrappers, fails with a clear typed error.
 */
object RawInputDetector {

    const val UNSUPPORTED_MESSAGE =
        "Unsupported RAW container. This build reads DNG (uncompressed or lossless-JPEG) and " +
            "Sony DSC-R1 .SR2 files only; .srw, ARW, CR2, NEF and other vendor RAW wrappers are " +
            "not supported."

    private data class Sniff(val hasDngVersion: Boolean, val hasSr2Signature: Boolean)

    fun detect(fileName: String?, bytes: ByteArray): RawContainer {
        val sniff = sniff(bytes)
        if (sniff.hasDngVersion) return RawContainer.DNG
        if (sniff.hasSr2Signature) return RawContainer.SR2
        val ext = extensionOf(fileName)
        return when (ext) {
            "dng" -> RawContainer.DNG
            "sr2" -> RawContainer.SR2
            else -> throw DngFormatException(unsupportedMessage(fileName))
        }
    }

    fun unsupportedMessage(fileName: String?): String {
        val ext = extensionOf(fileName)
        return if (ext.isNotEmpty() && ext != "dng" && ext != "sr2") {
            "Unsupported .$ext RAW container. This build reads DNG (uncompressed or lossless-JPEG) " +
                "and Sony DSC-R1 .SR2 files only; other vendor RAW wrappers are not supported."
        } else {
            UNSUPPORTED_MESSAGE
        }
    }

    private fun extensionOf(fileName: String?): String {
        if (fileName == null) return ""
        val base = fileName.substringAfterLast('/').substringAfterLast('\\')
        val dot = base.lastIndexOf('.')
        if (dot <= 0 || dot == base.length - 1) return ""
        return base.substring(dot + 1).lowercase()
    }

    private fun sniff(bytes: ByteArray): Sniff {
        return try {
            if (bytes.size < 8) return Sniff(false, false)
            val littleEndian = when {
                bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte() -> true
                bytes[0] == 'M'.code.toByte() && bytes[1] == 'M'.code.toByte() -> false
                else -> return Sniff(false, false)
            }
            if (u16(bytes, 2, littleEndian) != 42) return Sniff(false, false)
            val ifd0Long = u32(bytes, 4, littleEndian)
            if (ifd0Long > Int.MAX_VALUE || ifd0Long + 2 > bytes.size) return Sniff(false, false)
            val ifd0 = ifd0Long.toInt()
            val count = u16(bytes, ifd0, littleEndian)
            if (count > 4096) return Sniff(false, false)
            var hasDngVersion = false
            var hasSr2Private = false
            var model = ""
            for (i in 0 until count) {
                val e = ifd0 + 2 + i * 12
                if (e + 12 > bytes.size) return Sniff(false, false)
                val tag = u16(bytes, e, littleEndian)
                val type = u16(bytes, e + 2, littleEndian)
                val cnt = u32(bytes, e + 4, littleEndian)
                if (tag == 0xc612) {
                    hasDngVersion = true
                } else if (tag == 0xc634) {
                    hasSr2Private = true
                } else if (tag == 0x0110 && (type == 2 || type == 1 || type == 7) && cnt > 0 && cnt <= 256) {
                    val valueOffset = if (cnt <= 4) e + 8L else u32(bytes, e + 8, littleEndian)
                    if (valueOffset >= 0 && valueOffset + cnt <= bytes.size.toLong()) {
                        val raw = bytes.copyOfRange(valueOffset.toInt(), (valueOffset + cnt).toInt())
                        val end = raw.indexOf(0.toByte()).let { if (it < 0) raw.size else it }
                        model = String(raw, 0, end, Charsets.ISO_8859_1).trim()
                    }
                }
            }
            val isSr2 = hasSr2Private && model == "DSC-R1"
            Sniff(hasDngVersion, isSr2)
        } catch (_: Exception) {
            Sniff(false, false)
        }
    }

    private fun u16(data: ByteArray, offset: Int, littleEndian: Boolean): Int {
        if (offset < 0 || offset + 2 > data.size) throw IndexOutOfBoundsException()
        val b0 = data[offset].toInt() and 0xFF
        val b1 = data[offset + 1].toInt() and 0xFF
        return if (littleEndian) (b0 or (b1 shl 8)) else ((b0 shl 8) or b1)
    }

    private fun u32(data: ByteArray, offset: Int, littleEndian: Boolean): Long {
        if (offset < 0 || offset + 4 > data.size) throw IndexOutOfBoundsException()
        val b0 = data[offset].toLong() and 0xFFL
        val b1 = data[offset + 1].toLong() and 0xFFL
        val b2 = data[offset + 2].toLong() and 0xFFL
        val b3 = data[offset + 3].toLong() and 0xFFL
        return if (littleEndian) {
            b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        } else {
            (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }
    }
}
