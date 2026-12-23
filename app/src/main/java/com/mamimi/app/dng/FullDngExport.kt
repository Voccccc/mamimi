package com.mamimi.app.dng

import android.graphics.Bitmap
import com.mamimi.app.isp.IspSettings
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

/** Native-size development. Only the final Android bitmap spans the whole frame in RAM. */
object FullDngExport {
    fun cacheBytes(meta: DngMetadata) = meta.width.toLong() * meta.height * meta.samplesPerPixel * 2

    fun writeJpeg(
        file: File, meta: DngMetadata, settings: IspSettings, gain: Float,
        output: OutputStream, gradation: Float = 0f, cancelled: () -> Boolean = { false }
    ) {
        val (width, height) = OrientationTransform.dimensions(meta.width, meta.height, meta.orientation)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            renderBands(file, meta, settings, gain, cancelled, gradation) { pixels, x, y, w, h ->
                bitmap.setPixels(pixels, 0, w, x, y, w, h)
            }
            if (cancelled()) throw CancellationException()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 94, output)) {
                throw IOException("Could not encode full-resolution JPEG")
            }
        } finally {
            bitmap.recycle()
        }
    }

    internal fun renderBands(
        file: File, meta: DngMetadata, settings: IspSettings, gain: Float,
        cancelled: () -> Boolean = { false },
        gradation: Float = 0f,
        emit: (IntArray, Int, Int, Int, Int) -> Unit
    ) {
        val w = meta.width
        val h = meta.height
        val channels = meta.samplesPerPixel
        val rowBytes = w * channels * 2
        // Sharpening needs two rows on both sides. Even origins preserve Bayer phase.
        val rows = (250_000 / w / 2 * 2).coerceIn(2, 128)
        // CFA interpolation and high-ISO noise filtering each add one row of dependency.
        // Keep Bayer phase and include a row each for lens and CCD reconstruction.
        val extra = if (settings.mosaic || settings.lens != com.mamimi.app.isp.Lens.OFF) 2 else 0
        val halo = extra + if (meta.isCfa || (meta.iso ?: 0) >= 800) 4 else 2
        val bytes = ByteArray(rowBytes * (rows + 2 * halo))
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val black = IntArray(3) { meta.blackLevel.getOrElse(it) { meta.blackLevel[0] } }
        val scale = FloatArray(3) { 1f / (meta.whiteLevel.getOrElse(it) { meta.whiteLevel[0] } - black[it]) }
        RandomAccessFile(file, "r").use { input ->
            if (input.length() != cacheBytes(meta)) throw IOException("RAW cache incomplete. Reopen the DNG.")
            for (y in 0 until h step rows) {
                if (cancelled()) throw CancellationException()
                val end = minOf(y + rows, h)
                val start = maxOf(y - halo, 0)
                val bottom = minOf(end + halo, h)
                val count = bottom - start
                input.seek(start.toLong() * rowBytes)
                input.readFully(bytes, 0, count * rowBytes)
                view.rewind()
                val rgb = if (meta.isCfa) {
                    val cfa = ShortArray(count * w)
                    view.get(cfa)
                    DngDecoder.demosaicCfaBlock(meta.copy(height = count), cfa, 1, w, count)
                } else {
                    FloatArray(count * w * 3) { i ->
                        val c = i % 3
                        (((view.get().toInt() and 65535) - black[c]) * scale[c]).coerceIn(0f, 1f)
                    }
                }
                val band = DngLinearImage(w, count, rgb, meta.copy(orientation = 1), 0, gain, gradation, sensorY = start)
                val rendered = DngPipeline.render(band, settings, cancelled)
                val core = rendered.pixels.copyOfRange((y - start) * w, (end - start) * w)
                val oriented = OrientationTransform.apply(core, w, end - y, meta.orientation)
                val origin = when (meta.orientation) {
                    3, 4, 6, 7 -> h - end
                    else -> y
                }
                val transpose = meta.orientation >= 5
                emit(oriented.pixels, if (transpose) origin else 0, if (transpose) 0 else origin,
                    oriented.width, oriented.height)
            }
        }
    }
}
