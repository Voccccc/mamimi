# Mamimi v0.3 — DNG / Expert RAW JPEG XL Android prototype

[Download the latest APK](https://github.com/Voccccc/mamimi/releases/latest) · [Contributing](CONTRIBUTING.md)

**Mamimi** is an Android prototype for developing camera RAW files into a JPEG with an R1-style
look. v0.3 targets the **Galaxy S26 Ultra**: Samsung Pro mode RAW is a DNG, and current Samsung
**Expert RAW** saves a 16-bit linear **DNG 1.7 whose raw plane is JPEG XL (compression 52546)**.
v0.3 decodes that Expert RAW JPEG XL format.

Mamimi uses Sony SR2 colour matrices and tone tables with DNG sensor conversion, automatic
gradation, high-ISO chroma filtering and full-size JPEG development. See the
[Cyber-shot research and measured results](SONY_PROCESSING.md) for the camera evidence,
calibration comparisons and limits of this behavioral model. Hardware emulation remains incomplete.

## Supported inputs (v0.3)

| Input | Container / compression | Status |
| --- | --- | --- |
| DNG **LinearRaw** JPEG XL | DNG 1.7, strips only, compression **52546**; each strip is a bare JXL codestream or JXL container | **Supported for 12 MP and 50 MP Expert RAW** (verified on real Galaxy S24 Ultra Expert RAW files: 4000×3000 16-bit and 8152×6112 14-bit, one JXL-container strip each, `ForwardMatrix1/2`, `ColorMatrix1/2`, `AsShotNeutral`). S26 Ultra Expert RAW 12 MP is reported to use the same 4000×3000 one-strip construction. 200 MP JXL is rejected by the 55 MP cap. |
| DNG **LinearRaw** lossless JPEG / uncompressed | strips only; compression 7 (SOF3) or 1 | Supported. Bundled sample: **Galaxy S23 Ultra** DNG, 3648×2736, 12-bit, lossless JPEG |
| DNG **CFA** (Bayer 2×2) | strips only; compression 1 (including packed 12-bit / generic packed 10–16-bit) or 7 (lossless JPEG) | Supported (compression 1 exercised by **Samsung GX10** test-only sample: 3936×2624, 12-bit packed RGGB). CFA + JPEG XL shares the decoder path but has no real fixture test |
| Sony DSC-R1 **`.SR2`** | TIFF/IFD + SR2Private + encrypted SR2SubIFD; R1 pipeline and WB presets | Supported for imported files and existing tests (test-only sample; not bundled) |

**Explicitly not yet supported** (typed, readable error, never a crash):

- **200 MP Expert RAW (JPEG XL)** — the native decoder renders a whole frame and is capped at
  55 MP (~1.5 GB native memory at 50 MP). A clear size message is shown before any decode.
- **Tiled DNGs** (tile tags `0x0142`/`0x0143`/`0x0144`/`0x0145`); only strips are decoded.
  Both Expert RAW samples (12 MP and 50 MP) are single-strip files.
- **Deflate** DNG compression 8; **lossy JPEG** DNG compression 6 or SOF0/SOF2 streams.
- Unsupported CFA sizes (not 2×2), mixed `BitsPerSample`, bit depths outside 8–16 bits,
  `PlanarConfiguration != 1`, lossless JPEG sampling other than 1×1, multi-scan lossless JPEG,
  and EXIF orientations outside 1–8.
- `.srw`, `.arw`, `.cr2`, `.nef` and other vendor RAW wrappers/containers.
- Full-size export of SR2 and non-JXL LinearRaw files above 55 MP. These retain preview export.

The import cap is **160 MB** (50 MP Expert RAW DNG is ~64 MB). Decoded 50 MP JXL uses substantial
native memory — see Limitations. The JNI bridge reads rendered samples one scanline at a time
and streams full-size samples to the app cache during import. This removes a 285 MiB intermediate RGB16 buffer for
8152×6112 input. The decoder itself still renders a full frame.

## On-device Galaxy S26 Ultra notes

1. Update **Expert RAW** from Galaxy Store, then shoot **RAW** (12 MP or 50 MP) or **RAW+JPEG**.
   Newer Expert RAW saves DNG 1.7 with JPEG XL compression; older versions saved lossless-JPEG or
   uncompressed DNGs. Both are accepted. Tap **IMPORT DNG / RAW** (or **OPEN DNG**) and pick the
   `.dng` through Android's document picker (`*/*`).
2. **What should happen:** the app reads the DNG tags, decodes the JXL strip with the bundled
   native `libmamimi_jxl.so` (`jxl-oxide 0.12.6`), caches the proxy and renders it. Metadata shows
   e.g. `Galaxy S24 Ultra · 4000×3000 · 16-BIT · LINEAR DNG` and a source line containing
   `JPEG XL`. 12 MP yields a 2000×1500 cache (1500×2000 after orientation 6); 50 MP yields a
   2038×1528 cache (1528×2038 after orientation).
3. **50 MP is heavy.** On a desktop the real 50 MP Expert RAW DNG decoded in ~6–8 s and rendered
   in ~0.2 s; on a phone expect slower decode and roughly 1.5 GB of native working memory. If the
   device is memory-constrained, use 12 MP Expert RAW or Pro mode RAW. 200 MP shows the clear cap
   message. No physical Galaxy S26 Ultra was available here, so on-device memory/time is
   unverified.

## Build, test and install

Windows environment used for the verified build:

```bat
set "JAVA_HOME=%USERPROFILE%\.jdks\jdk21\jdk-21.0.13+9"
set "ANDROID_HOME=%USERPROFILE%\AppData\Local\Android\Sdk"
set "ANDROID_SDK_ROOT=%USERPROFILE%\AppData\Local\Android\Sdk"
set "PATH=%JAVA_HOME%\bin;%ANDROID_HOME%\platform-tools;%PATH%"
```

Native JPEG XL library (Rust crate in `native/jxl`, dependencies `jxl-oxide =0.12.6`, `jni 0.21.1`):

```bash
# Settings/toolchains used here: rustc 1.100.1 (x86_64-pc-windows-gnu) with the aarch64-linux-android
# target, Android NDK 28.2.13676358. Host linking here uses winlibs MinGW GCC because the system
# clang-22 toolchain lacks libgcc_eh; build-host.sh sets that linker path.
cd native/jxl
./build-host.sh       # -> target/release/mamimi_jxl.dll (JVM tests use this host build)
./build-android.sh    # -> app/src/main/jniLibs/arm64-v8a/libmamimi_jxl.so (16 KB ELF alignment)
```

From the repository root:

```bat
gradlew.bat :app:testDebugUnitTest :app:assembleDebug --console=plain
```

The Gradle test task passes `java.library.path=native/jxl/target/release` so the JUnit tests load
the host Rust library. Without a host build, the real-JXL tests skip via JUnit `Assume`; everything
else still runs.

Optional 50 MP real-fixture tests (the 64 MB fixture is not kept in test resources):

```bat
gradlew.bat :app:testDebugUnitTest -Pmamimi.expertraw50=C:\path\to\jxl_s24ultra_full.dng
```

Toolchain/plugins otherwise unchanged: Kotlin 2.2.20, AGP 8.13.2, Compose BOM 2025.11.01, minSdk 26,
compile/target 36. No LibRaw, no image libraries in the APK. The only added runtime native code is
our own `libmamimi_jxl.so`; the APK is arm64-v8a only (`ndk.abiFilters`).

Install with ADB or copy to the device:

```bat
adb install -r dist\Mamimi-prototype.apk
```

### Verified build/test status (last run)

- `gradlew.bat :app:testDebugUnitTest :app:assembleDebug -Pmamimi.expertraw50=... --offline --console=plain`
  → **BUILD SUCCESSFUL**.
- Unit tests: **53/53 passed**, 0 failed, 0 skipped with the private S26 fixture and three external files listed in
  [the reproduction notes](SONY_PROCESSING.md#reproduction).
  - `S26CalibrationTest` 1/1 — private 12 MP sample, patch comparison and full export
  - `VirtualCameraTest` 3/3 — metering, lens and mosaic response
  - `CcdCaptureTest` 3/3 — bypass, neutral response, profile noise, ISO scaling and preview coordinates
  - `CameraResponseTest` 4/4 — R1 profile data, two camera previews, F828 noise experiment and gradation
  - `Sr2ParserTest` 5/5 — R1 parser tests
  - `isp.PipelineTest` 7/7 — R1 pipeline tests
  - `DngParserTest` 7/7 — Galaxy, GX10, **real Expert RAW JXL metadata**, malformed inputs,
    Deflate/lossy/tile messages, raw dispatch
  - `LosslessJpegDecoderTest` 2/2 — full-resolution Galaxy lossless decode vs rawpy vectors
  - `DngPipelineTest` 10/10 — Galaxy and GX10 decode/render, look controls, orientation helper
  - `JxlExpertRawTest` **9/9** — native library loaded; exact raw JXL samples vs an independent
    libjxl/imagecodecs decode; step-2 subsampling; garbage/geometry-mismatch rejection; 12 MP
    DNG → cache → oriented render; >55 MP guard; real **50 MP Expert RAW** decode → cache →
    oriented render and native-size JPEG export (run with the external 50 MP fixture)
  - `MamimiUiScreenshotTest` 2/2 — launches the real `MainActivity`, loads the bundled Galaxy DNG,
    checks full screen, reset, and landscape controls, and captures screenshots
- Final APK **`dist\Mamimi-prototype.apk`**: **46,446,113 bytes** (44.3 MiB), SHA-256
  **`1DFA1143B23033D041F212228BE9AE57822EE23469EF09A5CB2DAD9A59493655`**.
  - `aapt2 dump badging`: package `com.mamimi.app`, versionCode **3**, versionName **0.3.0**,
    label `Mamimi`, minSdk 26, targetSdk 36, compileSdk 36, `native-code: 'arm64-v8a'`, launchable
    activity `com.mamimi.app.MainActivity`. No storage permissions (only the AndroidX
    `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`); `android:largeHeap="true"` is set.
  - Bundled `lib/arm64-v8a/libmamimi_jxl.so`: **2,391,264 bytes**, SHA-256
    **`7B4938AC129F2A1210A4E87615BFB4FFB02157712220344A623EF9152FEFEC17`**; ELF64 AArch64,
    LOAD segments aligned `0x4000` (16 KB).
  - Bundled `assets/sample_galaxy.dng`: unchanged CC0 Galaxy S23 Ultra DNG.
  - Signed with debug key; `apksigner verify` v2 OK.
- Screenshots:
  - `app/screenshots/mamimi_dng_initial.png`, `mamimi_dng_loaded.png`, `mamimi_dng_vivid.png`, `mamimi_dng_landscape.png` —
    Robolectric UI captures of the bundled Galaxy DNG path (updated v0.3 copy).
  - `app/screenshots/mamimi_expertraw_s24_render.png` — real **12 MP Expert RAW JXL** render
    (1500×2000, portrait after orientation 6, mean luma 0.3467).
  - `app/screenshots/mamimi_expertraw_s24_50mp_render.png` — real **50 MP Expert RAW JXL** render
    (1528×2038, mean luma 0.3323).

These checks are JVM/Robolectric plus native host-library tests. There is **no device or
emulator** in this environment: real Galaxy S26 Ultra decode/render time, memory pressure, native
`.so` loading and the SAF picker/export UI are unverified on hardware.

## Using the app

Choose **IMPORT DNG / RAW** to open your own photo or **LOAD SAMPLE DNG** to try the editor.
The preview stays above the scrolling controls on phones and beside them in wide landscape
windows. Tap the photo to inspect it full screen, then tap again or use Back to return.
**RESET LOOK** restores the default settings in one render. For supported DNGs the **FULL SIZE**
line reports the oriented export dimensions. The **PROXY** label refers to the preview only.

1. **LOAD SAMPLE DNG** — reads `assets/sample_galaxy.dng` (CC0 raw.pixls.us #6758), parses and
   decodes it on a background thread, caches the linear image, and renders the half-resolution
   proxy automatically.
2. **IMPORT DNG / RAW** — opens the document picker (`*/*`), reads the file on `Dispatchers.IO`
   with a 160 MB cap. Dispatch is by content then extension: DNG → `DngParser` → `DngDecoder`
   (compression 1 / 7 / 52546); `.SR2` with `DSC-R1` model + SR2Private → `Sr2Parser`;
   `.srw` and other containers produce a clear typed error.

After loading, the action row becomes **EXPORT JPEG**, **LOAD SAMPLE**, **OPEN DNG**. The
viewfinder shows a `PROXY <w>×<h>` chip (Galaxy: `PROXY 1824×1368`; 12 MP Expert RAW:
`PROXY 1500×2000`; 50 MP Expert RAW: `PROXY 1528×2038`) and the metadata block shows e.g.
`Galaxy S24 Ultra · 4000×3000 · 16-BIT · LINEAR DNG` plus a source line containing
`JPEG XL`. Errors (missing native ABI, 200 MP cap, Deflate/lossy/tiles, unsupported container)
are shown verbatim in the burnt-orange error panel.

Controls re-render from the decoded cache on `Dispatchers.Default`; a new control change cancels
the previous job:

- **VIRTUAL LENS** offers Off, Zoom and Compact. Compact has stronger edge softness,
  colour fringing and corner shading. Leave it off for a lens already present in the shot.
- **S26** is the experimental default meter on matching 12 MP Galaxy S26 Ultra main-camera
  lossless DNGs. It preserves capture exposure with a −⅓ EV offset. Select Original to compare
  the mean-based meter. See [calibration results](SONY_PROCESSING.md#galaxy-s26-ultra-main-camera).
- **METERING** offers Original, Multi for mixed light, Center for a central subject and Spot for
  a small subject at frame centre. These change development gain after capture.
- **DNG COLOUR** switches between Profile and Legacy. Profile is the corrected default.
- **CCD SAMPLING** appears with a CCD selected. Full RGB retains detail. Mosaic samples
  one filter at each site and interpolates neighbouring colours. Noise remains independent.
- **CCD SENSOR** defaults to Off. F828 simulates four colour channels and V3 uses three with stronger grain.
  **CCD NOISE** offers Off, Low, Auto and High. Auto follows EXIF ISO and assumes ISO 100 if unavailable.
  Noise Off keeps the virtual sensor colour response. Reset Look disables the sensor.
  Compare the same CC0 exposure with [Off](app/screenshots/sony_r1_standard.png),
  [F828](app/screenshots/ccd_F828.png) and [V3](app/screenshots/ccd_V3.png).
  The [sensor controls](app/screenshots/mamimi_dng_ccd.png) apply to DNG and R1 SR2 files.
- **WHITE BALANCE** — for DNG the R1 preset row is replaced by a fixed selected `AS SHOT (DNG)`
  chip (AsShotNeutral only; R1 WB presets are ignored for DNG). For imported `.SR2` the R1 presets
  `AUTO DAY CLOUD TUNG FLASH 4500K FLUOR` are available.
- **COLOUR**: `STD VIVID REAL` (active for both DNG and SR2).
- **SHARPNESS / CONTRAST / SATURATION** offer three levels. **A.G.C.S.** automatically
  adjusts contrast unless flash fired. **PICTURE EFFECT** offers monochrome and sepia.
  Both effects disable the saturation control.

### Full-resolution JPEG export

**EXPORT JPEG** opens the Android document picker and writes a quality-94 sRGB JPEG with the
current settings. No storage permission is needed. The two portrait Expert RAW fixtures export
at **3000×4000** and **6112×8152**. Export uses the raw image dimensions with orientation applied,
without upscaling or applying a separate default crop. SR2 stays at preview size.

During import, Mamimi saves unsigned 16-bit sensor samples in a temporary app-private file.
A 4000×3000 RGB frame uses 69 MiB of storage and an 8152×6112 frame uses 285 MiB. Keep at least
another 64 MiB free. Opening another image or clearing the editor releases this file. After
process death, the next DNG import clears orphaned files. If Android evicts the cache, reopen
the DNG. No full-size linear RGB float frame is kept in memory.

Export reads small bands, reuses the preview's global exposure and applies the same colour,
contrast, saturation and sharpening stages at native resolution. Each band includes two extra
rows on either side for sharpening, increased to four for Bayer interpolation or high-ISO filtering. Lens or mosaic adds two more rows per side. Only the final ARGB bitmap covers the whole frame (46 MiB or 190 MiB for
these examples), and it is recycled immediately after encoding. Those numbers exclude the
preview, band buffers, encoder and Android overhead. JPEG XL decoding is finished before
export begins. The full-frame JPEG XL decoder remains the main memory cost during import.

The longer-term target is the Sony Real Imaging Processor family. The R1-inspired rendering
profile is the current approximation. Hardware and firmware emulation remain incomplete.

## Architecture

```
app/src/main/java/com/mamimi/app/
  MainActivity.kt          edge-to-edge single activity, Compose entry point
  dng/FullDngExport.kt     Banded full-resolution development and JPEG encoding
  MamimiViewModel.kt       StateFlow UI state, IO/Default coroutines, DNG/SR2 dispatch + caches,
                           cancellation, SAF JPEG export, 160 MB cap
  dng/
    DngModels.kt           DngFormatException, DngMetadata, DngFile, summary formatting
    DngParser.kt           TIFF II/MM IFD/SubIFD parser, tag validation, compression gates
    LosslessJpegDecoder.kt SOF3 lossless JPEG (DC Huffman, predictors 1–7, DRI/RST, point
                           transform, 1×1 sampling, streaming consumer with stride)
    DngDecoder.kt          uncompressed / packed / lossless-JPEG / JPEG XL decode, CFA block
                           demosaic, linear cache (DngLinearImage); 55 MP JXL guard
    DngPipeline.kt         WB, colour matrices, auto-exposure, sRGB, R1-style look, orientation
    JxlNative.kt           Kotlin JNI bridge to libmamimi_jxl; typed native errors
    RawInputDetector.kt    DNG vs SR2 content/extension dispatch; unsupported container error
  isp/                     pure Kotlin/JVM, R1 path
    Sr2Models.kt, SonySr2Crypto.kt, Sr2Parser.kt, R1Pipeline.kt
  ui/
    MamimiTheme.kt, MamimiApp.kt
app/src/main/jniLibs/arm64-v8a/libmamimi_jxl.so   prebuilt arm64 JNI decoder (v0.3)
native/jxl/                Rust crate: jxl-oxide 0.12.6 + JNI wrapper, Cargo.lock
  build-host.sh            host build for JVM tests (mamimi_jxl.dll / libmamimi_jxl.so)
  build-android.sh         cross-compile aarch64-linux-android + copy into jniLibs
app/src/test/java/com/mamimi/app/
  dng/DngParserTest.kt     dng/JxlExpertRawTest.kt     dng/LosslessJpegDecoderTest.kt
  dng/DngPipelineTest.kt   isp/Sr2ParserTest.kt        isp/PipelineTest.kt
  MamimiUiScreenshotTest.kt
app/src/test/resources/    sample_galaxy.dng, sample_gx10.dng, sample_r1.sr2,
                           sample_expertraw_s24.dng (12 MP Expert RAW, local test fixture)
app/src/main/assets/       sample_galaxy.dng only
app/screenshots/           UI captures + two real Expert RAW JXL renders
```

### DNG container and raw decode

- `DngParser.parse(bytes): DngFile` accepts little-endian `II` and big-endian `MM` TIFF, reads
  IFD0 and its `SubIFDs` (`0x014a`), and picks the raw IFD as the IFD/SubIFD with
  PhotometricInterpretation 32803 (CFA) or 34892 (LinearRaw), positive width/height and valid
  `StripOffsets`. Colour/WB tags are read from the raw IFD first then IFD0. Every offset/count is
  range-checked; malformed/truncated/random bytes raise `DngFormatException`.
- Verified tags: Galaxy 3648×2736, Bits `[12,12,12]`, Compression 7, Photometric 34892, SPP 3,
  RowsPerStrip 2736, StripOffsets 3917051, StripByteCount 27394621, BlackLevel count 12 all 0,
  WhiteLevel `[4095,4095,4095]`, AsShotNeutral `[509/1024, 1, 287/512]`, DNGVersion 1.6,
  orientation 1, illuminants 21/17, ForwardMatrix1/2, ColorMatrix1/2. GX10 is `MM` big-endian:
  raw SubIFD offset 78614, 3936×2624, Bits 12, Compression 1, Photometric 32803, SPP 1,
  StripOffsets 137256, StripByteCount 15492096, CFA `RGGB`, Black 0, White 4095, AsShotNeutral
  `[256/419, 1, 256/292]`.
- Uncompressed samples support 8-bit and 16-bit storage in file byte order, and MSB-first packed
  samples for 9–15 bits (packed 12-bit GX10: two samples per 3 bytes, first
  `(b0<<4)|(b1>>4)`, second `((b1&0x0f)<<8)|b2`). Packed rows are byte-aligned.
- `LosslessJpegDecoder` implements compression 7 / ITU T.81 lossless JPEG (SOF3): SOI, SOF3
  precision 8–16 and 1 or 3 components, DHT DC canonical Huffman tables, DRI restart intervals
  with `FF 00` unstuffing and RST0–RST7, SOS DC table selectors, predictor 1–7, point transform,
  1×1 sampling, one interleaved scan (or 1-component CFA), EOI validation, typed errors. On the
  Galaxy strip it reproduces rawpy vectors at `(x=10,y=10)=[260,615,202]` and
  `(x=3647,y=2735)=[111,230,72]`.

### JPEG XL DNG (compression 52546) — new in v0.3

Real Expert RAW samples (downloaded for local testing, see Credits):

| Fixture | Geometry | Bits | DNG | Raw strip | Independent decode |
| --- | --- | --- | --- | --- | --- |
| Galaxy S24 Ultra Expert RAW 12 MP | 4000×3000 LinearRaw, orientation 6 | 16 | 1.7.0.0 | offset 3,479,859, 18,987,331 bytes, one strip | JXL container (`00 00 00 0C 4A 58 4C 20 0D 0A 87 0A`), linear P3 RGB, no XYB; libjxl/imagecodecs default decode gives raw RGB uint16 |
| Galaxy S24 Ultra Expert RAW 50 MP | 8152×6112 LinearRaw, orientation 6 | 14 | 1.7.0.0 | offset 7,084,422, 59,586,631 bytes, one strip | same container/encoding; white level 16383 |

Both carry `AsShotNeutral`, `ForwardMatrix1/2`, `ColorMatrix1/2`, `BlackLevel 0` and a
`ProfileGainTableMap` (`0xcd2d`) that this prototype **does not apply** (it is Samsung's local
tone-mapping hint; ignoring it makes the RAW flatter/darker before our auto-exposure and look).

- `DngParser` now accepts compression 52546; Deflate/lossy/tiled cases still raise their typed
  messages. `DngMetadata.rawSummary()` reports `JPEG XL`.
- `DngDecoder.decodeLinearJpegXl` passes each strip's offset/length/geometry
  (`width × rowsInStrip`, 3 channels, `BitsPerSample`, sampling `step`, row phase) to
  `JxlNative.decode`; Rust returns the proxy shorts and optionally writes the full-resolution rows to the export cache. The proxy
  dimensions follow the same rule as other DNGs: `step = ceil(max(w,h)/2048.0)`, giving
  **2000×1500** for 12 MP and **2038×1528** for 50 MP. A CFA JPEG XL branch (1 channel) exists
  and reuses the 2×2 block demosaic, but has no real-fixture test.
- Native decoder (`native/jxl/src/lib.rs`): `JxlImage::builder().alloc_tracker(...).read(src)` →
  `render_frame(0)` → `stream_no_alpha()` → `write_to_buffer(&mut Vec<u16>)`, following the
  DNG/JPEG XL approach. It verifies codestream width/height against the DNG strip, channel count
  against SPP, and rejects codestream-rotated segments (the DNG Orientation tag is authoritative).
  Samples below 16 bits are scaled back to the TIFF range as `round(v * (2^bits-1) / 65535)`
  (verified: 16-bit 12 MP values pass through exactly; 14-bit 50 MP values become
  `(0,0)=[69,120,57]`, full-res `(4000,3000)=[140,261,145]`). Decode runs under `catch_unwind`;
  failures throw `JxlDecodeException`, which Kotlin converts to `DngFormatException`.
- Decoder budget: `AllocTracker` limit `min(pixels × channels × 16, 1.5 GB)`; pixel cap **55 MP**
  covers 12 MP and 50 MP. The full 50 MP decode succeeds on the host with a 1.5 GB budget (it
  fails below ~1.2 GB); 200 MP is rejected before reading JXL data.
- Verified raw vectors (12 MP, independent imagecodecs/libjxl decode, 16-bit): full-res
  `(0,0)=[107,278,95]`, `(10,10)=[109,293,83]`, `(2000,1500)=[28,64,32]`,
  `(3999,2999)=[218,402,213]`; native step-2 proxy `(5,5)=[109,293,83]`,
  `(1000,750)=[28,64,32]`, `(1999,1499)=[216,399,211]` (full-res 3998,2998). All are asserted.
- The JNI library is **arm64-v8a only**, packaged uncompressed; ELF LOAD segments use `0x4000`
  alignment for Android 15+ 16 KB page devices. Host tests load `mamimi_jxl.dll` built from the
  exact same Rust source.

### DNG pipeline and cached re-render

`DngLinearImage` caches interleaved camera-space RGB floats (~30–37 MB for the proxies above),
metadata and decode time; the ViewModel keeps either this cache or `R1RawFile`. Standard controls
re-run only `DngPipeline.render` on the cache, and superseded jobs are cancelled.

`DngPipeline.render(image, settings): RenderResult` stages:

1. **White balance** from `AsShotNeutral`: `gain[c] = 1 / neutral[c]`, normalised so G=1; if
   neutral is missing/invalid gains are `[1,1,1]`. DNG ignores `IspSettings.wb`.
2. **Colour matrix** uses the embedded profile by default. For two calibrated illuminants,
   estimate the camera white and interpolate on reciprocal colour temperature. Convert the
   ForwardMatrix result from D50 to D65. For inverse ColorMatrix, adapt from the estimated
   source white directly to D65, applying white balance once. Legacy restores the old first
   matrix conversion. Missing matrices fall back to white-balanced RGB in Profile.
3. **Exposure and capture**. Original keeps mean Rec.709 metering for DNG
   (0.12 / mean, limited to 0.25–64×) and native SR2 exposure. Multi, Center and Spot
   use the preview to set one global gain. Virtual lens and optional CCD sampling run in
   linear light before the selected colour mode.
4. **Mode and gradation**. Apply the relative mode matrix and the measured 96-knot curve.
   The high-ISO chroma filter precedes the curve. A.G.C.S. or manual contrast, saturation,
   monochrome or sepia, then luma sharpening follow the curve.
5. **Output**. Quantise to 8-bit RGB and apply EXIF orientation. The tested 12 MP and 50 MP
   Expert RAW previews have mean luma 0.3467 and 0.3323 respectively.

### R1 SR2 development

The parser reads per-shot Standard, Vivid and Real matrices, response tables and the recorded
creative style. The crop on both samples begins at (16, 8) and covers 3888×2592. The editor
produces a 1944×1296 image. The DNG and SR2 paths share the rendering stages in
`CyberShotProcessing.kt`. [Research notes](SONY_PROCESSING.md) describe the inferred parameters.

## Honest limitations

- **Output limits**. The editor preview has a roughly 2048-pixel long edge. Full-size DNG
  JPEG export supports up to 55 MP and 65500 pixels per side. There is no camera capture or RAW writing.
- **50 MP memory/time**: the whole-frame `jxl-oxide` decode needs ~1.2–1.5 GB of native working
  memory and took ~6–8 s on the desktop host. It may be slow or be killed on memory-constrained
  phones; S26 Ultra hardware was not tested. 12 MP is the safer mode. 200 MP is refused (55 MP cap).
- **Still unsupported DNG features**: JPEG XL in tiles (only strips), Deflate, lossy JPEG, non-2×2
  CFA, non-1×1 lossless sampling, multi-scan lossless JPEG, planar != 1,
  and CFA JXL has no real-fixture coverage. `ProfileGainTableMap` (Samsung's local tone map) is
  ignored.
- **Calibration limits**. Two R1 scenes inform the colour and tone fit. The DNG translation,
  exposure, A.G.C.S., high-ISO filtering, sharpening and effects are approximations.
  The export colour space is sRGB. Sony firmware execution is unsupported.
- **Remaining gaps** include lens shading, highlight reconstruction and Samsung local tone maps.
- **Hardware unverified**: only JVM tests, a host build of the same Rust decoder and Robolectric
  screenshots were run. Real S26 Ultra `.so` loading, memory pressure, decode time and SAF UI are
  unverified. The APK supports **arm64-v8a only**.
- R1 `.SR2` remains import-only with no bundled sample and no SR2 UI screenshot test (parser and
  pipeline tests still run).

## Test coverage

- `Sr2ParserTest` (5): SR2 container/SubIFD facts, SR2Private decryption (`65 00 00 73`, 101
  entries), black/WB/preset metadata, EXIF formatting, known raw pixels/strip CRC32/min-max, typed
  failures for empty/short/random/truncated/wrong-model inputs.
- `isp.PipelineTest` (7): R1 renders (dimensions/alpha/mean luma/channel variance, Vivid
  chroma, Sharpness + vs − edge energy, Tungsten vs Daylight, contrast/saturation determinism).
- `DngParserTest` (7): Galaxy tags/version/matrices/neutral; GX10 SubIFD raw selection/CFA/neutral;
  invalid/truncated/random bytes; **Expert RAW JXL metadata** (model, 4000×3000, 16-bit,
  compression 52546, orientation 6, strip offset/count, DNG 1.7, WhiteLevel 65535, AsShotNeutral
  257/512, 1, 577/1024, FM1/FM2/CM1, JXL container signature, summary text); Deflate/lossy/tile
  messages; raw dispatch and `.srw` rejection.
- `LosslessJpegDecoderTest` (2): full 3648×2736 Galaxy lossless decode with rawpy vectors at
  `(10,10)` and `(3647,2735)`; truncated stream throws a typed error quickly.
- `DngPipelineTest` (10): dual-illuminant interpolation, neutral mapping, Galaxy cache dimensions/cached raw values, default render
  opacity/non-uniformity/mean-luma range and recomputed luma, Vivid vs Standard chroma, sharpness
  edge energy, contrast/saturation determinism + WB ignored, GX10 CFA cache/demosaic/render,
  all eight orientations and banded versus single-frame pixel equality for CFA and RGB.
- JxlExpertRawTest (9):
  - Full-resolution 12 MP and 50 MP exports under Robolectric native graphics, including
    JPEG dimensions, decoded image variation and a 12 MP sample omitted by proxy sampling.
  - `nativeDecoderIsLoaded` — host `libmamimi_jxl` loads and reports `jxl-oxide`.
  - `jxlNativeDecodesExactRawSamplesFromExpertRawDng` — full 4000×3000 decode (72M samples),
    four exact raw RGB vectors vs the independent libjxl decode.
  - `jxlNativeSubsamplesAtEvenStep` — 2000×1500 step-2 output, including the final proxy pixel
    mapping to full-res (3998,2998).
  - `jxlDecoderRejectsGarbageAndGeometryMismatch` — truncated JXL bytes and wrong expected width
    raise typed `DngFormatException` messages.
  - `expertRawDngDecodesToCacheAndRendersWithOrientation` — 12 MP DNG → 2000×1500 cache, exact
    normalised raw sample, orientation 6 → 1500×2000 render, mean luma range, deterministic
    re-render, Vivid differs; writes `mamimi_expertraw_s24_render.png`.
  - `jpegXlAboveFiftyMegapixelsIsRejectedBeforeDecoding` — re-labelled 16000×12000 header triggers
    the 55 MP guard before any JXL decode.
  - `fiftyMegapixelExpertRawDngDecodesWhenExternalFixtureIsProvided` (optional, enabled with
    `-Pmamimi.expertraw50=...`) — real 8152×6112 / 14-bit DNG, step-4 raw vectors, 2038×1528
    cache, orientation 6 → 1528×2038 render, mean luma range; writes
    `mamimi_expertraw_s24_50mp_render.png`. Skipped via `Assume` when the fixture is absent.
- `MamimiUiScreenshotTest` (2, 180 s timeout): launches `MainActivity`, captures initial screen
  (new Expert RAW/JPEG XL copy), clicks **LOAD SAMPLE DNG**, waits for `PROXY 1824×1368` and Galaxy
  metadata, verifies `AS SHOT (DNG)`, captures loaded screen, clicks **VIVID**, captures re-render, tests full-screen, reset, landscape and 3648×2736 export.
- Native host library loaded by tests: `native/jxl/target/release/mamimi_jxl.dll` (Windows GNU
  build linked with winlibs GCC); the Android `.so` is the same Rust crate cross-compiled with
  NDK 28.2.13676358.

## Credits and licenses

- **Background JPEG XL DNG research**: `unjxld` (`Booyaka101/unjxld`) README and fixture script;
  `photocraft` PR #2047 for the jxl-oxide DNG integration pattern (pinned `jxl-oxide =0.12.6`,
  exact 16-bit output, geometry/channel checks, sample scaling) — used as public documentation and
  API reference; our JNI wrapper was written for this project.
- **jxl-oxide 0.12.6** — pure-Rust JPEG XL decoder, MIT / Apache-2.0; **jni 0.21.1** crate.
  `imagecodecs`/libjxl was used only as an independent desktop oracle to generate test vectors and
  is not bundled in the APK.
- **Expert RAW test fixtures (not bundled in the APK; test-only, not redistributed by this
  project)**:
  - 12 MP: `https://mirrors.tnonline.net/misc/ExpertRAW/20251005_142149.dng` — 22,467,374 bytes,
    SHA-256 `4a1199366f604045a667d2a33d220690314d1f48a89bf1d68a55b49568eadbb4`, stored locally as
    `app/src/test/resources/sample_expertraw_s24.dng` so the 12 MP `JxlExpertRawTest` checks run
    by default. The local fixture is excluded from Git.
  - 50 MP: `https://mirrors.tnonline.net/misc/ExpertRAW/20251005_142222.dng` — 66,671,237 bytes,
    SHA-256 `f2811bf804be7da5ec9c3269539bba203aadb54711c66432b08121e0530e0ddf`; downloaded locally
    into the research cache, **not** committed to the repo; pass it with
    `-Pmamimi.expertraw50=...`.
  - `unjxld` notes these mirror samples are not redistributable; they are used locally for
    interoperability testing only. No Samsung JPEGs or profile data are bundled.
- **Galaxy S23 Ultra** DNG: raw.pixls.us entry #6758, CC0; bundled unchanged as
  `app/src/main/assets/sample_galaxy.dng` and `app/src/test/resources/sample_galaxy.dng`
  (31,311,854 bytes, SHA-256 `4f9d1b085b328b6c7ae21437c4106889cb38d52fab604a786091bf5fe5ef3da4`).
- **Samsung GX10** DNG: raw.pixls.us entry #1165, CC0; tests only as
  `app/src/test/resources/sample_gx10.dng` (16,966,445 bytes, SHA-256
  `44cbb7980b320c0920d999758eb8a3f27e6b98dd14afc3dfc135bc8526abda58`).
- **Sony DSC-R1** SR2: raw.pixls.us entry #3221, CC0; tests only as
  `app/src/test/resources/sample_r1.sr2` (21,035,488 bytes, SHA-256
  `921c5f2513dd1671a9089e73fc778fc3573bc4cb70a3a555d0414661d0e62274`).
- Format/tag knowledge was informed by publicly documented LibRaw/dcraw reference material; no
  LibRaw code or library is bundled. The parser, lossless JPEG decoder and pipeline are Kotlin;
  JPEG XL decoding is the bundled Rust crate described above.
- Samsung, Galaxy, Expert RAW, Sony and DSC-R1 are trademarks of their respective owners; this
  independent prototype is not affiliated with or endorsed by Samsung or Sony.

## Calibration / next steps

1. Test a real **Galaxy S26 Ultra Expert RAW** DNG (12 MP and 50 MP) on-device: confirm the
   arm64 `.so` loads, measure decode time/memory, and tune the 50 MP budget if needed.
2. Apply `ProfileGainTableMap` (0xcd2d) and build a Samsung Expert RAW + OOC JPEG corpus to fit
   tone/colour/auto-exposure and evaluate noise reduction and lens shading.
3. Add 200 MP JXL (streaming/row-wise or lower-memory decoder), tiled DNG/JXL, and further validation of Bayer interpolation.
4. Evaluate a streaming JPEG encoder to eliminate the last full-size ARGB bitmap.
