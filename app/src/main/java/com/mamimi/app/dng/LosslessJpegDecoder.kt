package com.mamimi.app.dng

/**
 * Decoded lossless JPEG frame facts (SOF3).
 */
data class LosslessJpegInfo(
    val width: Int,
    val height: Int,
    val precision: Int,
    val components: Int
)

/**
 * Sink receiving decoded samples as an interleaved stream in SOF component-index order. [samples]
 * is reused between calls; copy what you need. For a 3-component LinearRaw scan one MCU delivers
 * [R, G, B]; a 1-component CFA scan delivers a single sample. [y] already includes the caller's
 * strip row offset.
 */
fun interface LosslessJpegConsumer {
    fun onMcu(x: Int, y: Int, samples: IntArray, count: Int)
}

/**
 * Pure-Kotlin ITU T.81 lossless JPEG (SOF3) decoder sufficient for DNG compression 7: DC Huffman
 * tables, predictors 1–7, point transform, restart intervals and single-component / interleaved
 * scans with 1×1 sampling. It streams selected pixels through a consumer so a large LinearRaw
 * frame can be subsampled while decoding; full-width row buffers are still kept for prediction.
 */
object LosslessJpegDecoder {

    private const val MAX_DIMENSION = 100_000
    private const val MAX_DECODE_PIXELS = 100_000_000L

    fun decode(
        data: ByteArray,
        offset: Int,
        length: Int,
        rowOffset: Int = 0,
        sampleStride: Int = 1,
        consumer: LosslessJpegConsumer
    ): LosslessJpegInfo {
        try {
            return decodeInternal(data, offset, length, rowOffset, sampleStride.coerceAtLeast(1), consumer)
        } catch (e: DngFormatException) {
            throw e
        } catch (e: Exception) {
            throw DngFormatException(
                "Invalid or truncated lossless JPEG stream: ${e.message ?: e.javaClass.simpleName}"
            )
        }
    }

    private fun decodeInternal(
        data: ByteArray,
        offset: Int,
        length: Int,
        rowOffset: Int,
        sampleStride: Int,
        consumer: LosslessJpegConsumer
    ): LosslessJpegInfo {
        if (offset < 0 || length < 2 || offset.toLong() + length.toLong() > data.size.toLong()) {
            throw DngFormatException("Truncated DNG file: lossless JPEG strip lies outside the file")
        }
        val end = offset + length
        if ((data[offset].toInt() and 0xFF) != 0xFF || (data[offset + 1].toInt() and 0xFF) != 0xD8) {
            throw DngFormatException("Invalid lossless JPEG stream: missing SOI marker")
        }

        var precision = -1
        var frameWidth = -1
        var frameHeight = -1
        var componentCount = -1
        var componentIds = IntArray(0)
        val huffman = arrayOfNulls<HuffmanTable>(4)
        var restartInterval = 0

        var pos = offset + 2
        var scanStart = -1
        var scanPos = 0

        while (true) {
            val marker = readMarker(data, pos, end, "header")
            pos = marker.next
            when (marker.code) {
                0xD8 -> throw DngFormatException("Invalid lossless JPEG stream: duplicate SOI")
                0xD9 -> throw DngFormatException("Invalid lossless JPEG stream: EOI before SOS")
                0xD0, 0xD1, 0xD2, 0xD3, 0xD4, 0xD5, 0xD6, 0xD7 -> {
                    // Stray restart markers before the scan are ignored by tolerant decoders.
                }
                0x01 -> Unit // TEM
                0xC3 -> {
                    if (precision >= 0) throw DngFormatException("Invalid lossless JPEG stream: duplicate SOF3")
                    val seg = readSegment(data, pos, end, "SOF3")
                    pos = seg.end
                    val p = seg.start
                    if (seg.length < 6) throw DngFormatException("Invalid lossless JPEG SOF3 segment")
                    precision = data[p].toInt() and 0xFF
                    frameHeight = ((data[p + 1].toInt() and 0xFF) shl 8) or (data[p + 2].toInt() and 0xFF)
                    frameWidth = ((data[p + 3].toInt() and 0xFF) shl 8) or (data[p + 4].toInt() and 0xFF)
                    componentCount = data[p + 5].toInt() and 0xFF
                    if (seg.length < 6 + 3 * componentCount) {
                        throw DngFormatException("Truncated lossless JPEG SOF3 segment")
                    }
                    if (precision !in 8..16) {
                        throw DngFormatException("Unsupported lossless JPEG precision $precision; expected 8–16 bits")
                    }
                    if (frameWidth <= 0 || frameHeight <= 0 ||
                        frameWidth > MAX_DIMENSION || frameHeight > MAX_DIMENSION
                    ) {
                        throw DngFormatException("Invalid lossless JPEG frame size ${frameWidth}×$frameHeight")
                    }
                    if (componentCount != 1 && componentCount != 3) {
                        throw DngFormatException(
                            "Unsupported lossless JPEG component count $componentCount; expected 1 or 3"
                        )
                    }
                    if (frameWidth.toLong() * frameHeight.toLong() > MAX_DECODE_PIXELS) {
                        throw DngFormatException(
                            "Unsupported lossless JPEG frame ${frameWidth}×$frameHeight: too many pixels"
                        )
                    }
                    componentIds = IntArray(componentCount) { i ->
                        val cs = data[p + 6 + i * 3].toInt() and 0xFF
                        val hv = data[p + 7 + i * 3].toInt() and 0xFF
                        val tq = data[p + 8 + i * 3].toInt() and 0xFF
                        if ((hv ushr 4) != 1 || (hv and 0x0F) != 1) {
                            throw DngFormatException(
                                "Unsupported lossless JPEG sampling factor 0x${hv.toString(16)}; only 1×1 is supported"
                            )
                        }
                        if (tq != 0) {
                            throw DngFormatException("Invalid lossless JPEG SOF3 quantisation table $tq (expected 0)")
                        }
                        cs
                    }
                    if (componentIds.distinct().size != componentIds.size) {
                        throw DngFormatException("Invalid lossless JPEG SOF3: duplicate component ids")
                    }
                }
                0xC0, 0xC1, 0xC2, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF -> {
                    throw DngFormatException(
                        "Lossy or progressive JPEG DNG (SOF${marker.code - 0xC0}) is not supported. " +
                            "Only lossless JPEG (SOF3, DNG compression 7) is decoded."
                    )
                }
                0xC4 -> {
                    val seg = readSegment(data, pos, end, "DHT")
                    pos = seg.end
                    parseDht(data, seg.start, seg.length, huffman)
                }
                0xDD -> {
                    val seg = readSegment(data, pos, end, "DRI")
                    pos = seg.end
                    if (seg.length != 2) throw DngFormatException("Invalid lossless JPEG DRI segment")
                    restartInterval = ((data[seg.start].toInt() and 0xFF) shl 8) or
                        (data[seg.start + 1].toInt() and 0xFF)
                }
                0xDA -> {
                    val seg = readSegment(data, pos, end, "SOS")
                    scanStart = seg.start
                    scanPos = seg.end
                    break
                }
                else -> {
                    // APPn, COM and other unknown length-bearing segments are skipped.
                    val seg = readSegment(data, pos, end, "marker 0x${marker.code.toString(16)}")
                    pos = seg.end
                }
            }
        }

        if (precision < 0 || frameWidth <= 0 || frameHeight <= 0) {
            throw DngFormatException("Invalid lossless JPEG stream: missing SOF3 frame header")
        }
        if (scanStart < 0) throw DngFormatException("Invalid lossless JPEG stream: missing SOS")

        // --- SOS -----------------------------------------------------------------------------
        val p = scanStart
        if (scanPos - scanStart < 4) throw DngFormatException("Invalid lossless JPEG SOS segment")
        val ns = data[p].toInt() and 0xFF
        if (ns != componentCount) {
            throw DngFormatException(
                "Unsupported lossless JPEG scan: $ns scan component(s) for a $componentCount-component frame. " +
                    "Only one interleaved scan containing all components is supported."
            )
        }
        if (scanPos - scanStart < 1 + 2 * ns + 3) {
            throw DngFormatException("Truncated lossless JPEG SOS segment")
        }
        val scanComponentIndex = IntArray(ns)
        val scanTableId = IntArray(ns)
        val seen = BooleanArray(componentCount)
        for (i in 0 until ns) {
            val q = p + 1 + i * 2
            val cs = data[q].toInt() and 0xFF
            val tdTa = data[q + 1].toInt() and 0xFF
            val idx = componentIds.indexOf(cs)
            if (idx < 0) throw DngFormatException("Invalid lossless JPEG SOS: unknown component id $cs")
            if (seen[idx]) throw DngFormatException("Invalid lossless JPEG SOS: duplicate component id $cs")
            seen[idx] = true
            scanComponentIndex[i] = idx
            val td = (tdTa ushr 4) and 0x0F
            if (td !in 0..3) throw DngFormatException("Invalid lossless JPEG SOS DC table selector $td")
            if (huffman[td] == null) {
                throw DngFormatException("Invalid lossless JPEG stream: SOS references missing DC Huffman table $td")
            }
            scanTableId[i] = td
        }
        val paramBase = p + 1 + 2 * ns
        val predictor = data[paramBase].toInt() and 0xFF
        val se = data[paramBase + 1].toInt() and 0xFF
        val ahAl = data[paramBase + 2].toInt() and 0xFF
        val ah = (ahAl ushr 4) and 0x0F
        val pointTransform = ahAl and 0x0F
        if (predictor !in 1..7) {
            throw DngFormatException("Unsupported lossless JPEG predictor $predictor; expected 1–7")
        }
        if (se != 0) {
            throw DngFormatException("Invalid lossless JPEG SOS: spectral end $se (expected 0)")
        }
        if (ah != 0) {
            throw DngFormatException("Unsupported lossless JPEG successive approximation (Ah=$ah)")
        }
        if (pointTransform >= precision) {
            throw DngFormatException("Invalid lossless JPEG point transform $pointTransform for precision $precision")
        }
        val frameComponents = IntArray(ns) { scanComponentIndex[it] }
        val scanTables = Array(ns) { huffman[scanTableId[it]]!! }

        // --- Entropy-coded scan ---------------------------------------------------------------
        val effPrecision = precision - pointTransform
        val initialPredictor = 1 shl (effPrecision - 1)
        val mask = (1 shl effPrecision) - 1
        val reader = EntropyBitReader(data, scanPos, end)
        val currentRows = Array(componentCount) { IntArray(frameWidth) }
        val previousRows = Array(componentCount) { IntArray(frameWidth) }
        val outSamples = IntArray(componentCount)

        var mcu = 0
        var restartCount = 0
        var useInitialAfterRestart = false
        var posAfterScan = scanPos
        val totalMcus = frameWidth * frameHeight

        for (y in 0 until frameHeight) {
            for (x in 0 until frameWidth) {
                if (restartInterval > 0 && mcu > 0 && mcu % restartInterval == 0) {
                    reader.alignToByte()
                    val rstMarker = readEntropyMarker(data, reader.pos, end)
                    reader.pos = rstMarker.next
                    val expected = 0xD0 + (restartCount and 7)
                    if (rstMarker.code !in 0xD0..0xD7) {
                        throw DngFormatException(
                            "Truncated or malformed lossless JPEG stream: expected restart marker " +
                                "RST${restartCount and 7}, found 0x${rstMarker.code.toString(16)}"
                        )
                    }
                    if (rstMarker.code != expected) {
                        throw DngFormatException(
                            "Malformed lossless JPEG restart sequence: expected RST${restartCount and 7}, " +
                                "found RST${rstMarker.code - 0xD0}"
                        )
                    }
                    restartCount++
                    useInitialAfterRestart = true
                    posAfterScan = reader.pos
                }

                for (i in 0 until ns) {
                    val comp = frameComponents[i]
                    val table = scanTables[i]
                    val category = table.decode(reader)
                    if (category < 0 || category > 16) {
                        throw DngFormatException("Invalid lossless JPEG difference category $category")
                    }
                    val diff = if (category == 0) {
                        0
                    } else {
                        val v = reader.readBits(category)
                        if (v < (1 shl (category - 1))) v - ((1 shl category) - 1) else v
                    }

                    val prediction: Int
                    if (mcu == 0 || useInitialAfterRestart) {
                        prediction = initialPredictor
                    } else if (y == 0) {
                        prediction = currentRows[comp][x - 1] // left
                    } else if (x == 0) {
                        prediction = previousRows[comp][0] // above
                    } else {
                        val left = currentRows[comp][x - 1]
                        val up = previousRows[comp][x]
                        val upLeft = previousRows[comp][x - 1]
                        prediction = when (predictor) {
                            1 -> left
                            2 -> up
                            3 -> upLeft
                            4 -> left + up - upLeft
                            5 -> left + ((up - upLeft) shr 1)
                            6 -> up + ((left - upLeft) shr 1)
                            else -> (left + up) shr 1
                        }
                    }
                    val sample = (prediction + diff) and mask
                    currentRows[comp][x] = sample
                    outSamples[comp] = sample shl pointTransform
                }
                useInitialAfterRestart = false
                posAfterScan = reader.pos

                val globalY = y + rowOffset
                if (x % sampleStride == 0 && globalY % sampleStride == 0) {
                    consumer.onMcu(x, globalY, outSamples, componentCount)
                }

                mcu++
                if (mcu > totalMcus) {
                    throw DngFormatException("Invalid lossless JPEG stream: too many MCUs")
                }
            }
            // Swap current/previous row buffers for all components.
            for (c in 0 until componentCount) {
                val tmp = previousRows[c]
                previousRows[c] = currentRows[c]
                currentRows[c] = tmp
            }
        }

        // Byte-align after the last MCU and require EOI (reject additional scans).
        reader.alignToByte()
        val trailing = readEntropyMarker(data, reader.pos, end)
        when (trailing.code) {
            0xD9 -> Unit
            0xDA -> throw DngFormatException(
                "Unsupported lossless JPEG multi-scan stream; expected a single interleaved scan"
            )
            else -> throw DngFormatException(
                "Malformed lossless JPEG stream: expected EOI after scan, found 0x${trailing.code.toString(16)}"
            )
        }

        return LosslessJpegInfo(frameWidth, frameHeight, precision, componentCount)
    }

    // --- Marker / segment helpers ------------------------------------------------------------

    private data class Marker(val code: Int, val next: Int)

    private data class Segment(val start: Int, val length: Int, val end: Int)

    private fun readMarker(data: ByteArray, startPos: Int, end: Int, what: String): Marker {
        var p = startPos
        if (p >= end) throw DngFormatException("Truncated lossless JPEG stream: missing $what marker")
        // Tolerate stray padding bytes before a marker in headers.
        while (p < end && (data[p].toInt() and 0xFF) != 0xFF) p++
        while (p < end && (data[p].toInt() and 0xFF) == 0xFF) p++
        if (p >= end) throw DngFormatException("Truncated lossless JPEG stream: missing $what marker")
        val code = data[p].toInt() and 0xFF
        if (code == 0x00) throw DngFormatException("Invalid lossless JPEG stream: invalid marker 0xFF 0x00")
        return Marker(code, p + 1)
    }

    private fun readEntropyMarker(data: ByteArray, startPos: Int, end: Int): Marker {
        var p = startPos
        if (p >= end) throw DngFormatException("Truncated lossless JPEG stream: missing trailing marker")
        if ((data[p].toInt() and 0xFF) != 0xFF) {
            throw DngFormatException("Malformed lossless JPEG stream: expected marker after scan data")
        }
        while (p < end && (data[p].toInt() and 0xFF) == 0xFF) p++
        if (p >= end) throw DngFormatException("Truncated lossless JPEG stream: missing trailing marker")
        val code = data[p].toInt() and 0xFF
        if (code == 0x00) {
            throw DngFormatException("Malformed lossless JPEG stream: invalid marker 0xFF 0x00 after scan")
        }
        return Marker(code, p + 1)
    }

    private fun readSegment(data: ByteArray, startPos: Int, end: Int, what: String): Segment {
        if (startPos + 2 > end) {
            throw DngFormatException("Truncated lossless JPEG stream: missing $what length")
        }
        val length = ((data[startPos].toInt() and 0xFF) shl 8) or (data[startPos + 1].toInt() and 0xFF)
        if (length < 2) throw DngFormatException("Invalid lossless JPEG $what segment length $length")
        val segmentEnd = startPos + length
        if (segmentEnd > end) throw DngFormatException("Truncated lossless JPEG stream: $what segment")
        return Segment(startPos + 2, length - 2, segmentEnd)
    }

    private fun parseDht(data: ByteArray, start: Int, length: Int, tables: Array<HuffmanTable?>) {
        var p = start
        val end = start + length
        while (p < end) {
            if (p + 17 > end) throw DngFormatException("Truncated lossless JPEG DHT segment")
            val tcTh = data[p].toInt() and 0xFF
            val tc = (tcTh ushr 4) and 0x0F
            val th = tcTh and 0x0F
            if (tc != 0) {
                throw DngFormatException("Unsupported lossless JPEG AC Huffman table (Tc=$tc); DC tables only")
            }
            if (th !in 0..3) throw DngFormatException("Invalid lossless JPEG Huffman table id $th")
            val counts = IntArray(16) { i -> data[p + 1 + i].toInt() and 0xFF }
            var symbolCount = 0
            for (c in counts) symbolCount += c
            val symbolStart = p + 17
            if (symbolStart + symbolCount > end) {
                throw DngFormatException("Truncated lossless JPEG DHT symbols")
            }
            if (symbolCount <= 0) {
                throw DngFormatException("Invalid lossless JPEG DHT: empty Huffman table $th")
            }
            val symbols = IntArray(symbolCount) { i -> data[symbolStart + i].toInt() and 0xFF }
            for (s in symbols) {
                if (s > 16) throw DngFormatException("Invalid lossless JPEG Huffman symbol $s (expected 0–16)")
            }
            tables[th] = buildHuffman(counts, symbols)
            p = symbolStart + symbolCount
        }
    }

    private class HuffmanTable(
        val minCode: IntArray,
        val maxCode: IntArray,
        val valPtr: IntArray,
        val values: IntArray
    ) {
        fun decode(reader: EntropyBitReader): Int {
            var code = 0
            var len = 1
            while (len <= 16) {
                code = (code shl 1) or reader.readBit()
                if (code <= maxCode[len]) {
                    val index = valPtr[len] + code - minCode[len]
                    if (index in values.indices) return values[index]
                    throw DngFormatException("Malformed lossless JPEG Huffman table")
                }
                len++
            }
            throw DngFormatException("Invalid lossless JPEG Huffman code in entropy stream")
        }
    }

    private fun buildHuffman(counts: IntArray, symbols: IntArray): HuffmanTable {
        val minCode = IntArray(17) { -1 }
        val maxCode = IntArray(17) { -1 }
        val valPtr = IntArray(17)
        var code = 0
        var k = 0
        for (len in 1..16) {
            val count = counts[len - 1]
            if (count > 0) {
                if (code + count > (1 shl len)) {
                    throw DngFormatException("Invalid lossless JPEG Huffman table: overfull code tree")
                }
                minCode[len] = code
                maxCode[len] = code + count - 1
                valPtr[len] = k
                k += count
            }
            code = (code + count) shl 1
        }
        if (k != symbols.size) {
            throw DngFormatException("Invalid lossless JPEG Huffman table: symbol count mismatch")
        }
        return HuffmanTable(minCode, maxCode, valPtr, symbols)
    }

    private class EntropyBitReader(
        private val data: ByteArray,
        var pos: Int,
        private val end: Int
    ) {
        private var bitBuf = 0
        private var bitCount = 0

        fun readBit(): Int {
            if (bitCount == 0) fill()
            bitCount--
            return (bitBuf ushr bitCount) and 1
        }

        fun readBits(n: Int): Int {
            if (n == 0) return 0
            while (bitCount < n) fill()
            bitCount -= n
            return (bitBuf ushr bitCount) and ((1 shl n) - 1)
        }

        fun alignToByte() {
            bitBuf = 0
            bitCount = 0
        }

        private fun fill() {
            if (pos >= end) {
                throw DngFormatException("Truncated lossless JPEG stream: unexpected end of entropy data")
            }
            var b = data[pos].toInt() and 0xFF
            if (b == 0xFF) {
                if (pos + 1 >= end) {
                    throw DngFormatException("Truncated lossless JPEG stream: dangling 0xFF byte")
                }
                val next = data[pos + 1].toInt() and 0xFF
                if (next == 0x00) {
                    pos += 2
                    // b stays 0xFF
                } else {
                    throw DngFormatException(
                        "Malformed lossless JPEG stream: unexpected marker 0xFF 0x${next.toString(16)} " +
                            "before the scan was complete"
                    )
                }
            } else {
                pos++
            }
            bitBuf = (bitBuf shl 8) or b
            bitCount += 8
        }
    }
}
