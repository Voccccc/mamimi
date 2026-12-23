package com.mamimi.app.dng

/** Native JPEG XL decoder failure; carries a user-readable message from Rust/jxl-oxide. */
class JxlDecodeException(message: String) : RuntimeException(message)

/**
 * JNI bridge to the bundled Rust JPEG XL decoder (`native/jxl`, jxl-oxide).
 *
 * On Android the APK ships `libmamimi_jxl.so` for arm64-v8a in `jniLibs/`. On the host JVM the
 * Gradle test task passes `java.library.path` pointing at `native/jxl/target/release`, where the
 * same Rust code is built as a host library, so unit tests exercise the real decoder.
 */
object JxlNative {

    private const val LIB_NAME = "mamimi_jxl"

    private val loadError: Throwable? = try {
        System.loadLibrary(LIB_NAME)
        null
    } catch (t: Throwable) {
        t
    }

    val isAvailable: Boolean get() = loadError == null

    val unavailableMessage: String
        get() = "JPEG XL decoding is unavailable in this build (native $LIB_NAME library failed to load: " +
            "${loadError?.message ?: "missing for this device ABI"})."

    /** Native signature; returns unsigned 16-bit samples bit-cast into a ShortArray. */
    @JvmStatic
    private external fun nativeDecodeRows(
        data: ByteArray,
        offset: Int,
        length: Int,
        width: Int,
        height: Int,
        channels: Int,
        bits: Int,
        step: Int,
        rowPhase: Int,
        output: java.io.OutputStream?
    ): ShortArray

    @JvmStatic
    private external fun nativeVersion(): String

    fun version(): String {
        if (!isAvailable) return "unavailable (${loadError?.message ?: "load failed"})"
        return try {
            nativeVersion()
        } catch (t: Throwable) {
            "unavailable (${t.message ?: t.javaClass.simpleName})"
        }
    }

    /**
     * Decode one JPEG XL raw DNG segment (bare codestream or container) with jxl-oxide.
     *
     * @param offset byte offset of the strip in [data], @param length strip byte count
     * @param width expected codestream width, @param height expected rows in this segment
     * @param channels 3 for LinearRaw, 1 for CFA
     * @param bits TIFF BitsPerSample; lower depths are scaled back to that range inside Rust
     * @param step sample every `step`-th column and every `step`-th row
     * @param rowPhase local row offset in [0, step) so `(rowOffset + localRow) % step == 0`
     * @return interleaved samples at ceil(width/step) × rows, in DNG bit range
     */
    fun decode(
        data: ByteArray,
        offset: Int,
        length: Int,
        width: Int,
        height: Int,
        channels: Int,
        bits: Int,
        step: Int,
        rowPhase: Int,
        output: java.io.OutputStream? = null
    ): ShortArray {
        if (!isAvailable) throw DngFormatException(unavailableMessage)
        try {
            return nativeDecodeRows(data, offset, length, width, height, channels, bits, step, rowPhase, output)
                ?: throw JxlDecodeException("the native decoder returned no data")
        } catch (e: DngFormatException) {
            throw e
        } catch (e: JxlDecodeException) {
            throw DngFormatException("JPEG XL raw data could not be decoded: ${e.message}")
        } catch (e: UnsatisfiedLinkError) {
            throw DngFormatException(unavailableMessage)
        } catch (e: RuntimeException) {
            throw DngFormatException("JPEG XL raw data could not be decoded: ${e.message ?: "native error"}")
        }
    }
}
