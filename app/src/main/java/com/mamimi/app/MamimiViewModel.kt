package com.mamimi.app

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mamimi.app.dng.FullDngExport
import com.mamimi.app.dng.OrientationTransform
import java.io.File
import com.mamimi.app.dng.DngDecoder
import com.mamimi.app.dng.DngFormatException
import com.mamimi.app.dng.DngLinearImage
import com.mamimi.app.dng.DngParser
import com.mamimi.app.dng.DngPipeline
import com.mamimi.app.dng.RawContainer
import com.mamimi.app.dng.RawInputDetector
import com.mamimi.app.isp.IspSettings
import com.mamimi.app.isp.Meter
import com.mamimi.app.isp.PictureEffect
import com.mamimi.app.isp.CcdSensor
import com.mamimi.app.isp.CcdNoise
import com.mamimi.app.isp.R1ColorMode
import com.mamimi.app.isp.R1Pipeline
import com.mamimi.app.isp.R1RawFile
import com.mamimi.app.isp.Sr2FormatException
import com.mamimi.app.isp.Sr2Parser
import com.mamimi.app.isp.WbPreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface ExportState {
    data object Idle : ExportState
    data object Saving : ExportState
    data class Success(val fileName: String, val width: Int, val height: Int) : ExportState
    data class Error(val message: String) : ExportState
}

/**
 * Immutable UI state. The bitmap is the only large object here; decoded raw data lives in the
 * ViewModel cache, never in Compose state.
 */
data class UiState(
    val sourceName: String? = null,
    val metaSummary: String = DEFAULT_RAW_SUMMARY,
    val rawSummary: String = DEFAULT_RAW_SUMMARY,
    val settings: IspSettings = IspSettings(),
    val preview: Bitmap? = null,
    val fullSize: Pair<Int, Int>? = null,
    val previewWidth: Int = 0,
    val previewHeight: Int = 0,
    val renderTimeMs: Long = 0L,
    val hasRaw: Boolean = false,
    val isDng: Boolean = false,
    val isR1: Boolean = false,
    val flashFired: Boolean = false,
    val sourceMeter: Meter = Meter.ORIGINAL,
    val sourceMode: R1ColorMode = R1ColorMode.STANDARD,
    val isLoading: Boolean = false,
    val isRendering: Boolean = false,
    val error: String? = null,
    val exportState: ExportState = ExportState.Idle
) {
    val controlsEnabled: Boolean get() = hasRaw && !isLoading && exportState !is ExportState.Saving
    val canExport: Boolean get() = preview != null && !isLoading && !isRendering && exportState !is ExportState.Saving
}

const val DEFAULT_RAW_SUMMARY = "DNG / RAW · PREVIEW"

private sealed interface LoadedRaw {
    class Dng(val image: DngLinearImage) : LoadedRaw
    class R1(val file: R1RawFile) : LoadedRaw
}

class MamimiViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** Decoded caches kept in memory so control changes never re-read or re-decode the file. */
    private var r1File: R1RawFile? = null
    private var dngImage: DngLinearImage? = null
    private var fullCache: File? = null
    private var previewGain = 1f
    private var previewGradation = 0f

    override fun onCleared() {
        fullCache?.delete()
        super.onCleared()
    }

    private var loadJob: Job? = null
    private var renderJob: Job? = null
    private var exportJob: Job? = null

    @Volatile
    private var loadGeneration = 0L

    @Volatile
    private var renderGeneration = 0L

    @Volatile
    private var exportGeneration = 0L

    // --- Loading -----------------------------------------------------------------------------

    fun loadSample() {
        startLoad(initialName = SAMPLE_ASSET) {
            val app = getApplication<Application>()
            val bytes = app.assets.open(SAMPLE_ASSET).use { input -> readCapped(input) }
            SAMPLE_ASSET to bytes
        }
    }

    fun loadUri(uri: Uri) {
        val fallbackName = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringAfterLast(':')
            ?.takeIf { it.isNotBlank() }
            ?: "SELECTED RAW"
        startLoad(initialName = fallbackName) {
            val app = getApplication<Application>()
            val displayName = queryDisplayName(uri) ?: fallbackName
            val descriptor = app.contentResolver.openAssetFileDescriptor(uri, "r")
                ?: throw IOException("Could not open the selected document")
            descriptor.use { source ->
                val length = source.length
                source.createInputStream().use { input -> displayName to readCapped(input, length) }
            }
        }
    }

    private fun startLoad(initialName: String, reader: () -> Pair<String, ByteArray>) {
        if (_uiState.value.exportState is ExportState.Saving) return
        fullCache?.delete()
        fullCache = null
        loadGeneration++
        val loadGen = loadGeneration
        loadJob?.cancel()
        renderJob?.cancel()
        exportJob?.cancel()
        renderGeneration++
        exportGeneration++
        r1File = null // release the previous decoded frame before allocating the new one
        dngImage = null
        _uiState.update {
            it.copy(
                sourceName = initialName,
                metaSummary = DEFAULT_RAW_SUMMARY,
                rawSummary = DEFAULT_RAW_SUMMARY,
                fullSize = null,
                preview = null,
                previewWidth = 0,
                previewHeight = 0,
                renderTimeMs = 0L,
                hasRaw = false,
                isDng = false,
                isR1 = false,
                isLoading = true,
                isRendering = false,
                error = null,
                exportState = ExportState.Idle
            )
        }
        loadJob = viewModelScope.launch {
            var pending: File? = null
            try {
                val (name, bytes) = withContext(Dispatchers.IO) { reader() }
                ensureActive()
                if (loadGen != loadGeneration) return@launch
                val loaded = withContext(Dispatchers.Default) {
                    when (RawInputDetector.detect(name, bytes)) {
                        RawContainer.DNG -> {
                            val parsed = DngParser.parse(bytes)
                            val meta = parsed.metadata
                            if (meta.width.toLong() * meta.height > DngDecoder.MAX_JXL_PIXELS ||
                                maxOf(meta.width, meta.height) > 65500
                            ) {
                                // Larger non-JXL files retain their previous preview-only export.
                                LoadedRaw.Dng(DngDecoder.decode(parsed))
                            } else {
                                val dir = rawCacheDirectory(getApplication<Application>().cacheDir)
                                val required = FullDngExport.cacheBytes(meta)
                                if (dir.usableSpace < required + 64L * 1024 * 1024) {
                                    throw IOException("Free ${required / 1048576 + 65} MiB for full-size development.")
                                }
                                val temp = File.createTempFile("mamimi-", ".raw", dir)
                                pending = temp
                                val image = temp.outputStream().buffered(256 * 1024).use {
                                    DngDecoder.decode(parsed, full = it)
                                }
                                if (temp.length() != required) throw IOException("Incomplete RAW cache")
                                LoadedRaw.Dng(image)
                            }
                        }
                        RawContainer.SR2 -> LoadedRaw.R1(Sr2Parser.parse(bytes))
                    }
                }
                ensureActive()
                if (loadGen != loadGeneration) return@launch

                when (loaded) {
                    is LoadedRaw.Dng -> {
                        fullCache = pending
                        pending = null
                        dngImage = loaded.image
                        r1File = null
                        val meta = loaded.image.metadata
                        val meter = if (meta.supportsS26Meter) Meter.S26 else Meter.ORIGINAL
                        _uiState.update {
                            it.copy(
                                sourceName = name,
                                metaSummary = meta.metadataSummary(),
                                rawSummary = meta.rawSummary(),
                                hasRaw = true,
                                fullSize = fullCache?.let {
                                    OrientationTransform.dimensions(meta.width, meta.height, meta.orientation)
                                },
                                isDng = true,
                                flashFired = meta.flashFired,
                                sourceMeter = meter,
                                settings = it.settings.copy(meter = if (it.settings.meter == it.sourceMeter) meter else it.settings.meter),
                                sourceMode = R1ColorMode.STANDARD,
                                isR1 = false,
                                isLoading = false,
                                error = null
                            )
                        }
                    }
                    is LoadedRaw.R1 -> {
                        r1File = loaded.file
                        dngImage = null
                        val meta = loaded.file.metadata
                        _uiState.update {
                            it.copy(
                                sourceName = name,
                                metaSummary = meta.metadataSummary(),
                                rawSummary = meta.rawSummary(),
                                hasRaw = true,
                                isDng = false,
                                isR1 = true,
                                flashFired = meta.exif?.flashFired == true,
                                sourceMode = meta.exif?.creativeStyle ?: R1ColorMode.STANDARD,
                                sourceMeter = Meter.ORIGINAL,
                                settings = it.settings.copy(meter = if (it.settings.meter == Meter.S26) Meter.ORIGINAL else it.settings.meter, colorMode = meta.exif?.creativeStyle ?: it.settings.colorMode),
                                isLoading = false,
                                error = null
                            )
                        }
                    }
                }
                requestRender(_uiState.value.settings)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: DngFormatException) {
                if (loadGen == loadGeneration) failLoad(e.message ?: "Invalid DNG file")
            } catch (e: Sr2FormatException) {
                if (loadGen == loadGeneration) failLoad(e.message ?: "Invalid SR2 file")
            } catch (e: SecurityException) {
                if (loadGen == loadGeneration) failLoad("Permission denied while reading the selected file")
            } catch (e: IOException) {
                if (loadGen == loadGeneration) failLoad(e.message ?: "I/O error while reading the file")
            } catch (e: Exception) {
                if (loadGen == loadGeneration) {
                    failLoad("Could not load RAW: ${e.message ?: e.javaClass.simpleName}")
                }
            } catch (oom: OutOfMemoryError) {
                if (loadGen == loadGeneration) failLoad("Insufficient memory to import RAW. Try a smaller DNG.")
            } finally {
                pending?.delete()
            }
        }
    }

    private fun failLoad(message: String) {
        renderGeneration++
        renderJob?.cancel()
        r1File = null
        dngImage = null
        _uiState.update {
            it.copy(
                sourceName = null,
                metaSummary = DEFAULT_RAW_SUMMARY,
                rawSummary = DEFAULT_RAW_SUMMARY,
                fullSize = null,
                preview = null,
                previewWidth = 0,
                previewHeight = 0,
                renderTimeMs = 0L,
                hasRaw = false,
                isDng = false,
                isR1 = false,
                isLoading = false,
                isRendering = false,
                error = message
            )
        }
    }

    // --- Controls / rendering ----------------------------------------------------------------

    fun resetLook() = updateSettings { IspSettings(colorMode = _uiState.value.sourceMode, meter = _uiState.value.sourceMeter) }

    fun selectWb(preset: WbPreset) = updateSettings { it.copy(wb = preset) }

    fun selectColorMode(mode: R1ColorMode) = updateSettings { it.copy(colorMode = mode) }

    fun setSharpness(level: Int) = updateSettings { it.copy(sharpness = level.coerceIn(-1, 1)) }

    fun setContrast(level: Int) = updateSettings { it.copy(contrast = level.coerceIn(-1, 2)) }

    fun selectSensor(sensor: CcdSensor) = updateSettings {
        it.copy(sensor = sensor, noise = if (sensor == CcdSensor.OFF) CcdNoise.AUTO else it.noise)
    }

    fun changeCapture(change: (IspSettings) -> IspSettings) = updateSettings(change)

    fun selectNoise(noise: CcdNoise) = updateSettings { it.copy(noise = noise) }

    fun selectEffect(effect: PictureEffect) = updateSettings { it.copy(effect = effect) }

    fun setSaturation(level: Int) = updateSettings { it.copy(saturation = level.coerceIn(-1, 1)) }

    private fun updateSettings(transform: (IspSettings) -> IspSettings) {
        val current = _uiState.value
        val updated = transform(current.settings)
        if (updated == current.settings) return
        _uiState.update { it.copy(settings = updated) }
        if ((r1File != null || dngImage != null) && !_uiState.value.isLoading) {
            requestRender(updated)
        }
    }

    private fun requestRender(settings: IspSettings) {
        val dng = dngImage
        val r1 = r1File
        if (dng == null && r1 == null) return
        renderGeneration++
        val gen = renderGeneration
        renderJob?.cancel()
        _uiState.update { it.copy(isRendering = true, error = null) }
        renderJob = viewModelScope.launch {
            try {
                val (bitmap, result) = withContext(Dispatchers.Default) {
                    val result = if (dng != null) {
                        DngPipeline.render(dng, settings) {
                            gen != renderGeneration || !isActive
                        }
                    } else {
                        R1Pipeline.render(r1!!, settings) {
                            gen != renderGeneration || !isActive
                        }
                    }
                    val bitmap = Bitmap.createBitmap(
                        result.pixels,
                        result.width,
                        result.height,
                        Bitmap.Config.ARGB_8888
                    )
                    bitmap to result
                }
                if (gen != renderGeneration) return@launch
                previewGain = result.exposureGain
                previewGradation = result.gradation
                _uiState.update {
                    it.copy(
                        preview = bitmap,
                        previewWidth = result.width,
                        previewHeight = result.height,
                        renderTimeMs = result.renderTimeMs,
                        isRendering = false
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (gen == renderGeneration) {
                    _uiState.update {
                        it.copy(
                            isRendering = false,
                            error = "Render failed: ${e.message ?: e.javaClass.simpleName}"
                        )
                    }
                }
            }
        }
    }

    // --- Export ------------------------------------------------------------------------------

    fun suggestedExportName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val prefix = if (_uiState.value.isDng) "MAMIMI_DNG" else "MAMIMI_R1"
        return "${prefix}_$stamp.jpg"
    }

    fun onExportUriSelected(uri: Uri?, suggestedName: String) {
        if (uri == null) return // document picker cancelled
        val state = _uiState.value
        val bitmap = state.preview
        if (bitmap == null || !state.canExport) return
        val raw = fullCache
        val meta = dngImage?.metadata
        val gain = previewGain
        val gradation = previewGradation
        val size = state.fullSize ?: (bitmap.width to bitmap.height)
        exportGeneration++
        val gen = exportGeneration
        exportJob?.cancel()
        _uiState.update { it.copy(exportState = ExportState.Saving) }
        exportJob = viewModelScope.launch {
            try {
                val savedName = withContext(Dispatchers.IO) {
                    val app = getApplication<Application>()
                    val stream = app.contentResolver.openOutputStream(uri)
                        ?: throw IOException("Could not open the output document")
                    stream.use { output ->
                        if (state.fullSize != null) {
                            if (raw == null || meta == null || !raw.exists()) {
                                throw IOException("RAW cache expired. Reopen the DNG.")
                            }
                            FullDngExport.writeJpeg(raw, meta, state.settings, gain, output, gradation) { !isActive }
                        } else if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 94, output)) {
                            throw IOException("JPEG encoder returned false")
                        }
                        output.flush()
                    }
                    queryDisplayName(uri) ?: suggestedName
                }
                if (gen != exportGeneration) return@launch
                _uiState.update {
                    it.copy(
                        exportState = ExportState.Success(savedName, size.first, size.second)
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (oom: OutOfMemoryError) {
                if (gen == exportGeneration) _uiState.update {
                    it.copy(exportState = ExportState.Error("Not enough memory for full-size JPEG. Close other apps and retry."))
                }
            } catch (e: Exception) {
                if (gen == exportGeneration) {
                    _uiState.update {
                        it.copy(exportState = ExportState.Error(e.message ?: "Could not write JPEG"))
                    }
                }
            }
        }
    }

    // --- Helpers -----------------------------------------------------------------------------

    private fun readCapped(input: InputStream, length: Long = -1): ByteArray {
        if (length > MAX_FILE_BYTES) throw IOException("File is larger than 160 MB")
        if (length > 0) {
            // Most document providers supply the length. Allocate once instead of growing
            // and copying a second large buffer on the way into the decoder.
            val bytes = ByteArray(length.toInt())
            java.io.DataInputStream(input).readFully(bytes)
            if (input.read() != -1) throw IOException("File size changed during import. Reopen the DNG.")
            return bytes
        }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > MAX_FILE_BYTES) {
                throw IOException("File is larger than 160 MB")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            val resolver = getApplication<Application>().contentResolver
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index)?.takeIf { it.isNotBlank() } else null
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private var cleanedCache = false

        // An abrupt process exit can bypass onCleared. Reclaim only this app's
        // development files on the first DNG import in the next process.
        @Synchronized
        private fun rawCacheDirectory(cacheDir: File): File {
            val dir = File(cacheDir, "development")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create RAW cache")
            if (!cleanedCache) {
                dir.listFiles()?.filter { it.name.startsWith("mamimi-") && it.extension == "raw" }
                    ?.forEach { it.delete() }
                cleanedCache = true
            }
            return dir
        }

        const val SAMPLE_ASSET = "sample_galaxy.dng"

        /**
         * 160 MB import cap covers 50 MP Samsung DNGs (~80 MB) and 12 MP files. Reading a file of
         * this size still copies it into memory before decoding, so very large DNGs use a lot of RAM.
         */
        const val MAX_FILE_BYTES = 160 * 1024 * 1024
    }
}
