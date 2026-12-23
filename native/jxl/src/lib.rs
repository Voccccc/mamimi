//! JNI bridge for JPEG XL (ISO/IEC 18181) raw strips/tiles inside DNG 1.7 files
//! (Compression 52546). The heavy lifting is done by `jxl-oxide` (pure Rust).
//!
//! Kotlin side: `com.mamimi.app.dng.JxlNative.decode(...)`.
//! Returns interleaved unsigned-16 samples (packed into a Java short[]) sampled every
//! `step` pixels and scaled to the TIFF BitsPerSample range, or null on any failure.

use jni::objects::{JByteArray, JObject};
use jni::sys::{jint, jshortArray, jsize};
use jni::JNIEnv;
use jxl_oxide::{AllocTracker, JxlImage};
use std::panic::{catch_unwind, AssertUnwindSafe};

/// Cap for the in-memory full-frame decoder: 12 MP (4000x3000) and 50 MP (8152x6112) Expert RAW
/// JXL files fit. 50 MP needs substantial decoder memory plus the proxy; 200 MP is rejected
/// cleanly instead of risking a native OOM kill.
const MAX_PIXELS: u64 = 55_000_000;
const MAX_CHANNELS: u64 = 4;

fn decode_impl(
    src: &[u8],
    width: usize,
    height: usize,
    channels: usize,
    bits: u32,
    step: usize,
    phase: usize,
    mut save_row: Option<&mut dyn FnMut(&[u16]) -> Result<(), String>>,
) -> Result<Vec<u16>, String> {
    if width == 0 || height == 0 || channels == 0 || channels > MAX_CHANNELS as usize {
        return Err("invalid JXL raw geometry".into());
    }
    if !(8..=16).contains(&bits) {
        return Err("unsupported JXL raw bit depth".into());
    }
    if step == 0 || step > 64 || phase >= step {
        return Err("invalid JXL sampling step/phase".into());
    }
    let pixels = (width as u64)
        .checked_mul(height as u64)
        .ok_or_else(|| "JXL raw dimensions overflow".to_string())?;
    if pixels > MAX_PIXELS {
        return Err(format!(
            "JPEG XL DNG strip is {width}×{height} ({pixels} pixels); this prototype decodes up to {MAX_PIXELS} pixels"
        ));
    }
    let budget = pixels
        .saturating_mul(channels as u64)
        .saturating_mul(16)
        .min(1_500_000_000) as usize;

    catch_unwind(AssertUnwindSafe(|| {
        let image = JxlImage::builder()
            .alloc_tracker(AllocTracker::with_limit(budget))
            .read(src)
            .map_err(|e| format!("JPEG XL header/read failed: {e}"))?;
        let (jw, jh) = (image.width() as usize, image.height() as usize);
        if (jw, jh) != (width, height) {
            return Err(format!(
                "JPEG XL raw segment is {jw}×{jh}, expected {width}×{height}"
            ));
        }
        let render = image
            .render_frame(0)
            .map_err(|e| format!("JPEG XL decode failed: {e}"))?;
        let mut stream = render.stream_no_alpha();
        let got_channels = stream.channels() as usize;
        if got_channels != channels {
            return Err(format!(
                "JPEG XL raw segment has {got_channels} channel(s), expected {channels}"
            ));
        }
        // jxl-oxide applies the codestream orientation to the output stream. DNG raw
        // segments must already be upright (the TIFF Orientation tag is authoritative).
        if (stream.width() as usize, stream.height() as usize) != (width, height) {
            return Err(format!(
                "JPEG XL raw segment is rotated/flipped inside the codestream ({}×{} after orientation); DNG raw segments must be upright",
                stream.width(),
                stream.height()
            ));
        }
        let out_w = width.div_ceil(step);
        // Callers pass `phase` = (-rowOffset) mod step so every sampled local row maps to a
        // global row divisible by `step`, even when a DNG has several strips.
        let out_h = if height > phase {
            (height - 1 - phase) / step + 1
        } else {
            0
        };
        let mut out = vec![0u16; out_w * out_h * channels];
        // Keep only a scanline of the rendered frame alongside the proxy. At 50 MP
        // a second full RGB16 buffer would cost another ~285 MiB.
        let mut row = vec![0u16; width * channels];
        let scale = f64::from((1u32 << bits) - 1) / 65535.0;
        for y in 0..height {
            if stream.write_to_buffer(&mut row) != row.len() {
                return Err("JPEG XL raw segment was truncated".into());
            }
            if let Some(write) = save_row.as_mut() {
                if bits < 16 {
                    for v in &mut row {
                        *v = (f64::from(*v) * scale).round() as u16;
                    }
                }
                write(&row)?;
            }
            if y % step != phase {
                continue;
            }
            let start = (y / step) * out_w * channels;
            let dst = &mut out[start..start + out_w * channels];
            for (pixel, sample) in dst.chunks_exact_mut(channels).zip(row.chunks_exact(channels).step_by(step)) {
                pixel.copy_from_slice(sample);
            }
        }
        if bits < 16 && save_row.is_none() {
            for v in &mut out {
                *v = (f64::from(*v) * scale).round() as u16;
            }
        }
        Ok(out)
    }))
    .unwrap_or_else(|_| Err("JPEG XL decoder panicked on this segment".into()))
}

fn throw_java(env: &mut JNIEnv, msg: &str) {
    let _ = env.throw_new("com/mamimi/app/dng/JxlDecodeException", msg);
}

/// `JxlNative.decode(data, offset, length, width, height, channels, bits, step, rowPhase)`.
/// Returns `short[]` (unsigned 16-bit samples bit-cast to signed) or throws
/// `JxlDecodeException` with a readable message.
#[no_mangle]
pub extern "system" fn Java_com_mamimi_app_dng_JxlNative_nativeDecodeRows<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    data: JByteArray<'local>,
    offset: jint,
    length: jint,
    width: jint,
    height: jint,
    channels: jint,
    bits: jint,
    step: jint,
    row_phase: jint,
    output: JObject<'local>,
) -> jshortArray {
    if offset < 0 || length <= 0 || width <= 0 || height <= 0 || channels <= 0 || bits <= 0 ||
        step <= 0 || row_phase < 0 || row_phase >= step
    {
        throw_java(&mut env, "invalid JPEG XL raw decode arguments");
        return std::ptr::null_mut();
    }
    let total_len = match env.get_array_length(&data) {
        Ok(n) if n >= 0 => n,
        _ => {
            throw_java(&mut env, "could not read JPEG XL raw segment from Java");
            return std::ptr::null_mut();
        }
    };
    if (offset as i64) + (length as i64) > total_len as i64 {
        throw_java(&mut env, "JPEG XL raw segment lies outside the DNG byte array");
        return std::ptr::null_mut();
    }
    // Copy only the strip/tile bytes out of the DNG (not a Java-side copy of the strip).
    let mut region = vec![0i8; length as usize];
    if env.get_byte_array_region(&data, offset, &mut region).is_err() {
        throw_java(&mut env, "could not read JPEG XL raw segment from Java");
        return std::ptr::null_mut();
    }
    let src: &[u8] = unsafe { std::slice::from_raw_parts(region.as_ptr() as *const u8, region.len()) };
    // Reuse one Java byte array for a synchronous OutputStream.write per row.
    // Serialize little-endian RGB16 so the export cache is independent of TIFF byte order.
    let saving = !output.is_null();
    let mut buffer = None;
    let mut bytes = Vec::new();
    let mut write = |row: &[u16]| -> Result<(), String> {
        if buffer.is_none() {
            buffer = Some(env.new_byte_array((row.len() * 2) as jint).map_err(|e| e.to_string())?);
        }
        bytes.clear();
        bytes.extend(row.iter().flat_map(|v| v.to_le_bytes()).map(|v| v as i8));
        let array = buffer.as_ref().unwrap();
        env.set_byte_array_region(array, 0, &bytes).map_err(|e| e.to_string())?;
        env.call_method(&output, "write", "([B)V", &[array.into()]).map_err(|e| e.to_string())?;
        Ok(())
    };
    let result = decode_impl(
        src,
        width as usize,
        height as usize,
        channels as usize,
        bits as u32,
        step as usize,
        row_phase as usize,
        if saving { Some(&mut write) } else { None },
    );
    let samples = match result {
        Ok(v) => v,
        Err(msg) => {
            if !env.exception_check().unwrap_or(true) {
                throw_java(&mut env, &msg);
            }
            return std::ptr::null_mut();
        }
    };
    // u16 and jshort (i16) have identical size/alignment and every bit pattern is valid.
    let signed: &[i16] =
        unsafe { std::slice::from_raw_parts(samples.as_ptr() as *const i16, samples.len()) };
    match env.new_short_array(samples.len() as jsize) {
        Ok(arr) => {
            if env.set_short_array_region(&arr, 0, signed).is_err() {
                throw_java(&mut env, "could not return JPEG XL samples to Java");
                return std::ptr::null_mut();
            }
            arr.into_raw()
        }
        Err(_) => {
            throw_java(&mut env, "out of memory returning JPEG XL samples to Java");
            std::ptr::null_mut()
        }
    }
}

/// `JxlNative.version()` — lets the app/tests show which native decoder is loaded.
#[no_mangle]
pub extern "system" fn Java_com_mamimi_app_dng_JxlNative_nativeVersion<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jni::sys::jstring {
    let text = "mamimi_jxl 0.1.0 / jxl-oxide 0.12.6";
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
