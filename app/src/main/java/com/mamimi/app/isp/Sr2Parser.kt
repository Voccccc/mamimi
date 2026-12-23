package com.mamimi.app.isp

/**
 * Pure Kotlin parser for the Sony DSC-R1 ".SR2" container.
 *
 * It reads the little-endian TIFF IFD chain, locates the Raw SubIFD and the SR2Private IFD, decrypts
 * the encrypted SR2SubIFD with [SonySr2Crypto], and extracts the processing metadata (black level,
 * white-balance levels and presets, optional EXIF, optional crop tag). Every malformed input is
 * turned into a [Sr2FormatException].
 */
object Sr2Parser {

    const val UNSUPPORTED_MESSAGE = "This prototype supports Sony DSC-R1 .SR2 files only"

    private const val TYPE_BYTE = 1
    private const val TYPE_ASCII = 2
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4
    private const val TYPE_RATIONAL = 5
    private const val TYPE_UNDEFINED = 7

    private const val R1_RAW_WIDTH = 3984
    private const val R1_RAW_HEIGHT = 2608
    private const val R1_BITS = 14
    private const val R1_CFA = "GRBG"
    private const val MAX_IFD_ENTRIES = 4096
    private const val MAX_ENCRYPTED_BLOCK = 16 * 1024 * 1024

    private val PRESET_TAGS = listOf(
        0x7480 to WbPreset.DAYLIGHT,
        0x7481 to WbPreset.CLOUDY,
        0x7482 to WbPreset.TUNGSTEN,
        0x7483 to WbPreset.FLASH,
        0x7484 to WbPreset.K4500,
        0x7486 to WbPreset.FLUORESCENT
    )

    private data class TiffEntry(
        val tag: Int,
        val type: Int,
        val count: Int,
        /** Offset in the byte array being parsed where this entry's value bytes begin. */
        val dataOffset: Int,
        /** Offset of the 4-byte value/offset field inside the IFD entry. */
        val valueFieldOffset: Int,
        val dataSize: Int
    )

    private data class IfdResult(val entryCount: Int, val entries: List<TiffEntry>)

    /**
     * Parses a complete SR2 file. On success the returned [R1RawFile] owns a copy of just the raw
     * strip bytes, so the caller can release the full file buffer.
     */
    fun parse(fileBytes: ByteArray): R1RawFile {
        try {
            return parseInternal(fileBytes)
        } catch (e: Sr2FormatException) {
            throw e
        } catch (e: Exception) {
            throw Sr2FormatException("Invalid or truncated SR2 file: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun parseInternal(data: ByteArray): R1RawFile {
        if (data.size < 8) throw Sr2FormatException("Invalid SR2 file: too short to be a TIFF container")
        if (data[0] != 0x49.toByte() || data[1] != 0x49.toByte()) {
            throw Sr2FormatException("Invalid SR2 file: not a little-endian ('II') TIFF")
        }
        if (u16Le(data, 2) != 42) throw Sr2FormatException("Invalid SR2 file: bad TIFF magic number")

        val ifd0OffsetLong = u32LeLong(data, 4)
        val ifd0Offset = checkedOffset(ifd0OffsetLong, data.size.toLong(), "IFD0")
        val ifd0 = parseIfd(data, ifd0Offset, baseOffset = 0L, strict = true)

        val make = ifd0.entries.firstOrNull { it.tag == 0x010f }
            ?.let { readAscii(data, it) } ?: ""
        val model = ifd0.entries.firstOrNull { it.tag == 0x0110 }
            ?.let { readAscii(data, it) } ?: ""

        if (model != "DSC-R1" || (make.isNotEmpty() && !make.equals("SONY", ignoreCase = true))) {
            throw Sr2FormatException(UNSUPPORTED_MESSAGE)
        }

        // --- Raw SubIFD -------------------------------------------------------------------------
        val subIfdsEntry = ifd0.entries.firstOrNull { it.tag == 0x014a }
            ?: throw Sr2FormatException("Invalid SR2 file: missing SubIFDs tag (0x014a)")
        val rawIfdOffsetLong = readIntValue(data, subIfdsEntry)
            ?: throw Sr2FormatException("Invalid SR2 file: unreadable SubIFDs offset")
        val rawIfdOffset = checkedOffset(rawIfdOffsetLong, data.size.toLong(), "Raw SubIFD")
        val rawIfd = parseIfd(data, rawIfdOffset, baseOffset = 0L, strict = true)

        val rawWidth = readTagInt(data, rawIfd, 0x0100)
            ?: throw Sr2FormatException("Invalid SR2 file: raw SubIFD missing ImageWidth (0x0100)")
        val rawHeight = readTagInt(data, rawIfd, 0x0101)
            ?: throw Sr2FormatException("Invalid SR2 file: raw SubIFD missing ImageLength (0x0101)")
        val bits = readTagInt(data, rawIfd, 0x0102) ?: 0
        val compression = readTagInt(data, rawIfd, 0x0103) ?: 1
        val cfaPattern = readCfaPattern(data, rawIfd.entries.firstOrNull { it.tag == 0x828e })

        if (rawWidth != R1_RAW_WIDTH || rawHeight != R1_RAW_HEIGHT ||
            bits != R1_BITS || compression != 1 || cfaPattern != R1_CFA
        ) {
            throw Sr2FormatException(
                "Unsupported DSC-R1 RAW layout: expected ${R1_RAW_WIDTH}×$R1_RAW_HEIGHT " +
                    "$R1_BITS-bit $R1_CFA, got ${rawWidth}×$rawHeight $bits-bit cfa=$cfaPattern"
            )
        }

        val stripOffsetLong = readTagIntLong(data, rawIfd, 0x0111)
            ?: throw Sr2FormatException("Invalid SR2 file: raw SubIFD missing StripOffsets (0x0111)")
        val stripByteCountLong = readTagIntLong(data, rawIfd, 0x0117)
            ?: throw Sr2FormatException("Invalid SR2 file: raw SubIFD missing StripByteCounts (0x0117)")
        val rowsPerStrip = readTagInt(data, rawIfd, 0x0116) ?: rawHeight
        val sonyRawFileType = readTagInt(data, rawIfd, 0x7000) ?: 0

        val minimumStripBytes = rawWidth.toLong() * rawHeight.toLong() * 2L
        if (stripByteCountLong < minimumStripBytes) {
            throw Sr2FormatException("Truncated SR2 file: raw strip is smaller than the image")
        }
        val stripEnd = stripOffsetLong + stripByteCountLong
        if (stripOffsetLong < 0L || stripOffsetLong > Int.MAX_VALUE ||
            stripByteCountLong > Int.MAX_VALUE || stripEnd > data.size.toLong()
        ) {
            throw Sr2FormatException("Truncated SR2 file: raw strip extends past the end of the file")
        }
        val stripOffset = stripOffsetLong.toInt()
        val stripByteCount = stripByteCountLong.toInt()

        val previewOffsetLong = ifd0.entries.firstOrNull { it.tag == 0x0201 }
            ?.let { readIntValue(data, it) } ?: 0L
        val previewLengthLong = ifd0.entries.firstOrNull { it.tag == 0x0202 }
            ?.let { readIntValue(data, it) } ?: 0L
        if (previewOffsetLong > Int.MAX_VALUE || previewLengthLong > Int.MAX_VALUE ||
            previewOffsetLong + previewLengthLong > data.size.toLong()
        ) {
            throw Sr2FormatException("Truncated SR2 file: embedded preview extends past the end of the file")
        }
        val previewOffset = previewOffsetLong.toInt()
        val previewLength = previewLengthLong.toInt()

        // --- SR2Private IFD and encrypted SR2SubIFD ---------------------------------------------
        val privateEntry = ifd0.entries.firstOrNull { it.tag == 0xc634 }
            ?: throw Sr2FormatException("Invalid SR2 file: missing SR2Private tag (0xc634)")
        // The tag is UNDEFINED/BYTE count 4 (or LONG) whose four bytes are an absolute u32 offset.
        if (privateEntry.dataSize != 4) {
            throw Sr2FormatException("Invalid SR2 file: unexpected SR2Private tag size")
        }
        val privateOffsetLong = u32LeLong(data, privateEntry.dataOffset)
        val privateOffset = checkedOffset(privateOffsetLong, data.size.toLong(), "SR2Private")
        val privateIfd = parseIfd(data, privateOffset, baseOffset = 0L, strict = true)

        val encryptedOffsetLong = privateIfd.entries.firstOrNull { it.tag == 0x7200 }
            ?.let { readIntValue(data, it) }
            ?: throw Sr2FormatException("Invalid SR2 file: SR2Private missing 0x7200 offset")
        val encryptedLengthLong = privateIfd.entries.firstOrNull { it.tag == 0x7201 }
            ?.let { readIntValue(data, it) }
            ?: throw Sr2FormatException("Invalid SR2 file: SR2Private missing 0x7201 length")
        val keyEntry = privateIfd.entries.firstOrNull { it.tag == 0x7221 }
            ?: throw Sr2FormatException("Invalid SR2 file: SR2Private missing 0x7221 key")
        if (keyEntry.dataSize < 4) {
            throw Sr2FormatException("Invalid SR2 file: SR2SubIFD key is too short")
        }
        val key = u32LeLong(data, keyEntry.dataOffset).toInt()

        if (encryptedLengthLong <= 0L || encryptedLengthLong > MAX_ENCRYPTED_BLOCK.toLong()) {
            throw Sr2FormatException("Invalid SR2 file: implausible SR2SubIFD length $encryptedLengthLong")
        }
        if (encryptedOffsetLong < 0L || encryptedOffsetLong > Int.MAX_VALUE ||
            encryptedOffsetLong + encryptedLengthLong > data.size.toLong()
        ) {
            throw Sr2FormatException("Truncated SR2 file: encrypted SR2SubIFD extends past the end of the file")
        }
        val encryptedOffset = encryptedOffsetLong.toInt()
        val encryptedLength = encryptedLengthLong.toInt()
        val decrypted = SonySr2Crypto.decrypt(data, encryptedOffset, encryptedLength, key)
        val sr2Ifd = parseIfd(
            decrypted,
            ifdOffset = 0,
            baseOffset = encryptedOffsetLong,
            strict = false
        )

        fun decryptedShorts(tag: Int, count: Int): IntArray? {
            val entry = sr2Ifd.entries.firstOrNull { it.tag == tag } ?: return null
            if (entry.type != TYPE_SHORT || entry.count != count) return null
            return IntArray(count) { i -> u16Le(decrypted, entry.dataOffset + i * 2) }
        }

        val blackLevel = decryptedShorts(0x7300, 4)
            ?: throw Sr2FormatException("Invalid SR2 metadata: missing BlackLevel (0x7300)")
        val autoWb = decryptedShorts(0x7302, 4)
        val asShotWb = decryptedShorts(0x7303, 4) ?: autoWb
            ?: throw Sr2FormatException("Invalid SR2 metadata: missing white-balance levels (0x7303)")
        val presets = HashMap<WbPreset, IntArray>()
        for ((tag, preset) in PRESET_TAGS) {
            decryptedShorts(tag, 3)?.let { presets[preset] = it }
        }
        val cropRect = decryptedShorts(0x74c3, 4)

        val exif = parseExif(data, ifd0)

        val metadata = Sr2Metadata(
            make = make,
            model = model,
            rawWidth = rawWidth,
            rawHeight = rawHeight,
            bitsPerSample = bits,
            compression = compression,
            cfaPattern = cfaPattern,
            stripOffset = stripOffset,
            rowsPerStrip = rowsPerStrip,
            stripByteCount = stripByteCount,
            sonyRawFileType = sonyRawFileType,
            previewOffset = previewOffset,
            previewLength = previewLength,
            cropRect = cropRect,
            sr2PrivateOffset = privateOffset,
            sr2SubIfdOffset = encryptedOffset,
            sr2SubIfdLength = encryptedLength,
            sr2SubIfdKey = key,
            decryptedSubIfd = decrypted,
            decryptedEntryCount = sr2Ifd.entryCount,
            blackLevel = blackLevel,
            asShotWb = asShotWb,
            autoWb = autoWb,
            wbPresets = presets,
            profiles = readProfiles(decrypted, encryptedOffsetLong, sr2Ifd),
            exif = exif
        )
        val rawStrip = data.copyOfRange(stripOffset, stripOffset + stripByteCount)
        return R1RawFile(metadata, rawStrip)
    }

    // --- TIFF helpers -------------------------------------------------------------------------

    // TIFF field type sizes: 1 BYTE, 2 ASCII, 3 SHORT, 4 LONG, 5 RATIONAL,
    // 6 SBYTE, 7 UNDEFINED, 8 SSHORT, 9 SLONG, 10 SRATIONAL, 11 FLOAT, 12 DOUBLE.
    private fun typeSize(type: Int): Int = when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11 -> 4
        5, 10, 12 -> 8
        else -> 0
    }

    private fun parseIfd(
        data: ByteArray,
        ifdOffset: Int,
        baseOffset: Long,
        strict: Boolean
    ): IfdResult {
        requireRange(data, ifdOffset, 2, "IFD header")
        val entryCount = u16Le(data, ifdOffset)
        if (entryCount > MAX_IFD_ENTRIES) {
            throw Sr2FormatException("Invalid SR2 file: implausible IFD entry count ($entryCount)")
        }
        requireRange(data, ifdOffset + 2, entryCount * 12, "IFD entries")
        val entries = ArrayList<TiffEntry>(entryCount)
        for (i in 0 until entryCount) {
            val entryOffset = ifdOffset + 2 + i * 12
            val tag = u16Le(data, entryOffset)
            val type = u16Le(data, entryOffset + 2)
            val countLong = u32LeLong(data, entryOffset + 4)
            val unit = typeSize(type)
            if (unit == 0) continue // unknown TIFF types are ignored, like standard readers do
            if (countLong > Int.MAX_VALUE) {
                if (strict) throw Sr2FormatException("Invalid SR2 file: tag 0x${tag.toString(16)} count overflow")
                continue
            }
            val count = countLong.toInt()
            val totalLong = countLong * unit.toLong()
            if (totalLong > Int.MAX_VALUE) {
                if (strict) throw Sr2FormatException("Invalid SR2 file: tag 0x${tag.toString(16)} size overflow")
                continue
            }
            val total = totalLong.toInt()
            val valueFieldOffset = entryOffset + 8
            val dataOffset: Int
            if (total <= 4) {
                dataOffset = valueFieldOffset
            } else {
                val absolute = u32LeLong(data, valueFieldOffset)
                val relative = absolute - baseOffset
                if (relative < 0L || relative > data.size.toLong() - total.toLong()) {
                    if (strict) {
                        throw Sr2FormatException(
                            "Truncated SR2 file: value of tag 0x${tag.toString(16)} lies outside the file"
                        )
                    }
                    continue // values outside the decrypted block are skipped per SR2 layout
                }
                dataOffset = relative.toInt()
            }
            entries.add(TiffEntry(tag, type, count, dataOffset, valueFieldOffset, total))
        }
        return IfdResult(entryCount, entries)
    }

    private fun requireRange(data: ByteArray, offset: Int, length: Int, what: String) {
        if (offset < 0 || length < 0 || offset > data.size - length) {
            throw Sr2FormatException("Truncated SR2 file: $what")
        }
    }

    private fun u16Le(data: ByteArray, offset: Int): Int {
        requireRange(data, offset, 2, "16-bit read")
        return (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun u32LeLong(data: ByteArray, offset: Int): Long {
        requireRange(data, offset, 4, "32-bit read")
        return (data[offset].toLong() and 0xFFL) or
            ((data[offset + 1].toLong() and 0xFFL) shl 8) or
            ((data[offset + 2].toLong() and 0xFFL) shl 16) or
            ((data[offset + 3].toLong() and 0xFFL) shl 24)
    }

    private fun checkedOffset(value: Long, fileSize: Long, what: String): Int {
        if (value < 0L || value > Int.MAX_VALUE.toLong() || value >= fileSize) {
            throw Sr2FormatException("Invalid SR2 file: $what offset outside file")
        }
        return value.toInt()
    }

    private fun readAscii(data: ByteArray, entry: TiffEntry): String? {
        if (entry.type != TYPE_ASCII || entry.count <= 0) return null
        val raw = data.copyOfRange(entry.dataOffset, entry.dataOffset + entry.count)
        var end = raw.indexOf(0.toByte())
        if (end < 0) end = raw.size
        return String(raw, 0, end, Charsets.ISO_8859_1).trim()
    }

    private fun readIntValue(data: ByteArray, entry: TiffEntry): Long? {
        return when (entry.type) {
            TYPE_BYTE -> if (entry.dataSize >= 1) (data[entry.dataOffset].toInt() and 0xFF).toLong() else null
            TYPE_UNDEFINED -> if (entry.dataSize >= 1) (data[entry.dataOffset].toInt() and 0xFF).toLong() else null
            TYPE_SHORT -> if (entry.dataSize >= 2) u16Le(data, entry.dataOffset).toLong() else null
            TYPE_LONG -> if (entry.dataSize >= 4) u32LeLong(data, entry.dataOffset) else null
            else -> null
        }
    }

    private fun readTagIntLong(data: ByteArray, ifd: IfdResult, tag: Int): Long? {
        val entry = ifd.entries.firstOrNull { it.tag == tag } ?: return null
        return readIntValue(data, entry)
    }

    private fun readTagInt(data: ByteArray, ifd: IfdResult, tag: Int): Int? {
        val value = readTagIntLong(data, ifd, tag) ?: return null
        if (value < 0L || value > Int.MAX_VALUE) return null
        return value.toInt()
    }

    private fun readCfaPattern(data: ByteArray, entry: TiffEntry?): String {
        if (entry == null || (entry.type != TYPE_BYTE && entry.type != TYPE_UNDEFINED)) return "?"
        if (entry.count < 4 || entry.dataSize < 4) return "?"
        val sb = StringBuilder(4)
        for (i in 0 until 4) {
            sb.append(
                when (data[entry.dataOffset + i].toInt() and 0xFF) {
                    0 -> 'R'
                    1 -> 'G'
                    2 -> 'B'
                    else -> '?'
                }
            )
        }
        return sb.toString()
    }

    private fun readProfiles(bytes: ByteArray, base: Long, root: IfdResult): Map<R1ColorMode, SonyProfile> {
        val offsets = root.entries.firstOrNull {
            it.tag == 0x74c0 && it.type == TYPE_LONG && it.count in 1..8
        } ?: return emptyMap()
        val profiles = mutableMapOf<R1ColorMode, SonyProfile>()
        for (i in 0 until offsets.count) {
            val offset = u32LeLong(bytes, offsets.dataOffset + i * 4) - base
            if (offset !in 0L until bytes.size.toLong()) continue
            val entries = try {
                parseIfd(bytes, offset.toInt(), base, false).entries
            } catch (_: Sr2FormatException) {
                continue
            }
            val name = entries.firstOrNull { it.tag == 0x7770 && it.count in 1..16 } ?: continue
            val mode = R1ColorMode.entries.firstOrNull {
                it.name.equals(readAscii(bytes, name), ignoreCase = true)
            } ?: continue
            fun shorts(tag: Int, n: Int): IntArray? {
                val e = entries.firstOrNull { it.tag == tag && it.type == TYPE_SHORT && it.count == n }
                    ?: return null
                return IntArray(n) { u16Le(bytes, e.dataOffset + it * 2) }
            }
            val profile = SonyProfile.decode(
                shorts(0x7600, 12) ?: continue,
                shorts(0x7630, 96) ?: continue,
                shorts(0x7631, 96) ?: continue
            ) ?: continue
            profiles[mode] = profile
        }
        return profiles
    }

    // --- Optional EXIF ------------------------------------------------------------------------

    private fun parseExif(data: ByteArray, ifd0: IfdResult): ExifInfo? {
        return try {
            val exifOffsetEntry = ifd0.entries.firstOrNull { it.tag == 0x8769 } ?: return null
            val offsetLong = readIntValue(data, exifOffsetEntry) ?: return null
            if (offsetLong < 0L || offsetLong >= data.size.toLong() || offsetLong > Int.MAX_VALUE) return null
            val exifIfd = parseIfd(data, offsetLong.toInt(), baseOffset = 0L, strict = true)
            val exposure = readRational(data, exifIfd, 0x829a)
            val fNumber = readRational(data, exifIfd, 0x829d)
            val iso = readTagInt(data, exifIfd, 0x8827)?.takeIf { it > 0 }
            val flash = readTagInt(data, exifIfd, 0x9209)?.and(1) == 1
            val style = exifIfd.entries.firstOrNull { it.tag == 0x927c }?.let { maker ->
                try {
                    val note = parseIfd(data, maker.dataOffset, 0L, false)
                    val tag = note.entries.firstOrNull { it.tag == 0xb020 && it.count in 1..16 }
                    val name = tag?.let { readAscii(data, it) }
                    R1ColorMode.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                } catch (_: Sr2FormatException) { null }
            }
            ExifInfo(exposure, fNumber, iso, flash, style)
        } catch (_: Exception) {
            null // EXIF is optional and must never break raw loading
        }
    }

    private fun readRational(data: ByteArray, ifd: IfdResult, tag: Int): Rational? {
        val entry = ifd.entries.firstOrNull { it.tag == tag } ?: return null
        if (entry.type != TYPE_RATIONAL || entry.count != 1 || entry.dataSize < 8) return null
        val numerator = u32LeLong(data, entry.dataOffset)
        val denominator = u32LeLong(data, entry.dataOffset + 4)
        if (denominator == 0L) return null
        return Rational(numerator, denominator)
    }
}
