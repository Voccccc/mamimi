# Sony Real Imaging Processor research and calibration

Mamimi models observable parts of the Cyber-shot image pipeline. It uses camera-supplied colour and tone data from two DSC-R1 files, with a separate translation for phone DNGs. The sources below describe several generations of hardware. They do not establish that those generations share one transfer function, or that the RAW converter parameters correspond directly to physical register values.

## What Sony documented

| Camera | Evidence | What Mamimi does with it |
| --- | --- | --- |
| [DSC-F828, 2003](https://sony.mediaroom.com/2003-08-15-Eight-Megapixels-Just-Part-of-the-Picture-With-Sonys-Latest-High-End-Digital-Camera) | Sony describes a linear matrix mapping four sensor colours to three output channels. Its [Japanese announcement](https://www.sony.jp/CorporateCruise/Press/200309/03-0916/) describes a processor developed for the four-colour CCD. | Keep sensor conversion separate from mode rendering. An RGB Samsung image has no independent fourth sensor channel. F828 SRF development remains unsupported. |
| [DSC-V3](https://www.sony.jp/cyber-shot/products/archive/DSC-V3/feature_1.html) and [DSC-H1](https://www.sony.jp/CorporateCruise/Press/200505/05-0518/) | The V3 shares the processor branding. Sony associates the H1 with interpolation and low noise. | Full-size Bayer development retains measured sites and interpolates green using local gradients. This is Mamimi’s implementation. The public descriptions give no kernel coefficients. |
| [DSC-R1, 2005](https://www.sony.jp/CorporateCruise/Press/200509/05-0913B/) | Sony calls this a further development of the processor. The [manual, pp. 63–64](https://www.sony.jp/cyber-shot/emdown/data/R1_trouble.pdf#page=63) describes colour, monochrome, sepia, three adjustment levels and A.G.C.S. The [converter notes on p. 94](https://www.sony.jp/cyber-shot/emdown/data/R1_trouble.pdf#page=94) explain the name Real for the colour rendition associated with Adobe RGB. | Use the three named SR2 profiles, read the recorded mode, offer effects, and bypass automatic gradation when EXIF says flash fired. The app outputs sRGB JPEGs. Selecting Real does not create an Adobe RGB file. |
| [DSC-W70/W100](https://sony.mediaroom.com/2006-02-25-Sonys-Latest-Cyber-Shot-W-Series-Cameras-Fuse-Performance-and-Design) and [DSC-T30](https://sony.mediaroom.com/2006-04-06-New-Sony-Cyber-shot-Camera-Clears-Up-Lifes-Blurry-Moments) | Sony associates these cameras with Real Imaging Processor circuitry and Clear RAW noise reduction for high sensitivity. | Model this behaviour using ISO-dependent chroma smoothing. Sony’s filter design, thresholds and hardware partitioning are unknown. |

## What the files actually contain

The CC0 [raw.pixls.us R1 capture #3221](https://raw.pixls.us/getfile.php/3221/nice/Sony%20-%20DSC-R1%20-%2014bit%2014bit%20uncompressed%20%283%3A2%29.SR2) and [rawsamples.ch R1 capture](https://www.rawsamples.ch/raws/sony/r1/RAW_SONY_R1.SR2) each contain three SR2DataIFDs referenced by tag 0x74c0. The second file is external and has SHA-256 529cdcbe90a067e49e20d8ad29f302d3f7d62522a2d6bab8acdf3ddb370459c8.

* Tag 0x7770 names Standard, Real and Vivid. MakerNote 0xb020 selects the recorded style. Both files give a crop rectangle of (16, 8) through (3904, 2600) with exclusive upper bounds.
* Tag 0x7600 has three rows of four words. The last column is zero. Interpreting each other word as signed 15-bit and dividing by 1024 gives nearly unit row sums. The matrices differ between shots. Mamimi checks the ranges and sums and uses the shot’s own matrix when valid.
* Tag 0x7630 provides 96 increasing samples ending at 4095. The corresponding 0x7631 outputs end at 1023. Tag 0x7632 duplicates 0x7631 on these files. The tables match across captures for each mode. Interpolation from zero gives a 4096-entry response per mode. At input 128 the measured outputs are 149 for Standard, 203 for Real and 118 for Vivid.
* The ordering, signed fixed-point interpretation, linear interpolation and raw exposure scale are inferred. I compared several input scales and matrix placements against both previews. The deployed model subtracts black, applies white balance and the matrix, and maps one corrected sensor unit to 0.30 input codes. The application never reads a preview to synthesize the developed image. The preview comparison runs in tests only.
* For DNG, Mamimi preserves the file’s own white balance and uses the embedded colour profile. It applies the relative transform M(mode) × inverse(M(Standard)) from the CC0 reference in linear RGB, followed by the selected response. Standard therefore leaves the DNG matrix intact. This transfer is a creative choice. The two R1 measurements do not quantify a Samsung-to-Sony match.

## Calibration results

Each comparison divides the camera preview and the developed image into the same 40 × 26 normalized grid. The score is mean absolute error over 3,120 channel averages in 8-bit RGB. Lower is closer. The old default was Standard for both files. The new default follows the shot. This comparison includes the crop correction and the choice of mode.

| Scene | Camera reference | Earlier default | New default |
| --- | --- | ---: | ---: |
| raw.pixls.us #3221, poppies | 640 × 424 Real | 4.99 | 3.44 |
| rawsamples.ch R1 | 640 × 424 Standard | 10.08 | 1.60 |

The earlier measurements used the prior renderer and Pillow decoding of the embedded JPEG. Regression tests use Android bitmap decoding under Robolectric. Small decoder and rounding differences are possible. Both scenes informed the fit. Neither is a held-out test. The metric suppresses texture and does not evaluate fine detail, JPEG quality, noise spectrum or perceptual colour error. There is no Vivid reference capture. The flower scene still shows differences in shadow colour and petal highlights.

[Original embedded preview](app/screenshots/sony_r1_camera.jpg) · [Mamimi Real](app/screenshots/sony_r1_real.png) · [Standard](app/screenshots/sony_r1_standard.png) · [Vivid](app/screenshots/sony_r1_vivid.png)

## Behaviours with estimated parameters

**A.G.C.S.** uses the 5th, 50th and 95th percentiles of preview luma. A bright upper tail and dark median trigger shadow lift. A narrow range triggers midtone expansion. Flash suppresses both. Export reuses the same exposure and correction across every band. The numeric thresholds and curve shapes are estimates. No matched A.G.C.S. on/off capture was available.

**Noise reduction** starts at EXIF ISO 800. It averages chroma among four neighbours of similar linear luminance and reconstructs green to maintain luminance. The strength increases up to ISO 2560. Missing ISO leaves this filter off. Expert RAW may already have noise reduction applied.

**F828 experiment.** The [CC0 F828 sample #1351](https://raw.pixls.us/data/Sony/DSC-F828/DSC06227.SRF) has SHA-256 07739f94bcab0c7e198d418ac65172d0dce04bb84a7683ecffd0bfe4b32f6d79. Its 640 × 480 embedded JPEG and both R1 previews use 4:2:2 sampling with different quantization tables. Mamimi still uses Android JPEG quality 94. For a controlled filter test, CameraResponseTest squares normalized preview values as a rough linearization and adds seeded colour noise at constant luma. Against a clean pass of that same scene, RGB error fell from 6.90 to 4.47 at simulated ISO 1600. This measures removal of injected noise. It cannot establish how the F828 rendered its original sensor data.

**Remaining limits.** The mode-specific 0x7609–0x760d data, local colour corrections, sharpening, picture-effect colour values and internal rounding have no verified mapping. The SR2 development path remains half size. A physically faithful model would require many more matched shots, including exposure ramps, neutral patches, high ISO pairs, colour charts, full-size camera JPEGs and mode brackets.

## Reproduction

Run the following with the host JPEG XL library installed as described in README.md. Point the three properties at the external samples. The CC0 R1 fixture is already in the tests. The extra files are not shipped in the APK.

~~~bat
gradlew.bat :app:testDebugUnitTest :app:assembleDebug -Pmamimi.r1standard=C:\samples\RAW_SONY_R1.SR2 -Pmamimi.f828=C:\samples\DSC06227.SRF -Pmamimi.expertraw50=C:\samples\jxl_s24ultra_full.dng
~~~

CameraResponseTest reports the measured errors in the Gradle test XML. DngPipelineTest compares banded export against single-frame rendering across all eight orientations with simulated ISO 1600 and a shared gradation correction.

## Optional CCD capture model

With CCD Sensor enabled, Mamimi converts linear scene RGB into virtual sensor channels after the source white balance and colour calibration, before the selected Cyber-shot colour mode, tone curve, effects and sharpening. For SR2 the Standard matrix provides the linear working space and the selected profile is applied as a relative matrix. Off keeps the original per-shot path. DNG exposure is metered once from the original scene so noise cannot alter the exposure between edits.

The [DSC-F828](https://sony.mediaroom.com/2003-08-15-Eight-Megapixels-Just-Part-of-the-Picture-With-Sonys-Latest-High-End-Digital-Camera) uses a four-colour filter. The [DSC-V3 manual, p. 147](https://www.sony.jp/cyber-shot/emdown/data/V3_opening.pdf#page=147) describes a primary-colour CCD. The code uses the respective numerical colour calibration matrices from [LibRaw’s camera table](https://github.com/LibRaw/LibRaw/blob/master/src/tables/colordata.cpp). To reproduce the forward coefficients, multiply the camera matrix by the standard linear sRGB-to-D65 XYZ matrix and normalize each row to unit sum. The inverse for V3 and least-squares pseudoinverse for F828 return RGB. The estimated residual channel mixing is 27% for V3 and 15% for F828. These weights give the two profiles distinct colour even with noise disabled. Three source values cannot recover an independent emerald measurement. The extra F828 channel is a projection of the available RGB.

The [EMVA linear sensor model](https://www.emva.org/wp-content/uploads/EMVA1288Linear_4.0Release.pdf) motivates signal-dependent variance plus a read floor. Mamimi adds a deterministic approximation of shot and read noise, a weaker fixed column offset, saturation and 12-bit quantization. Effective capacities of 26,000 and 16,000 electrons and read noise of 6 and 7 electrons for F828 and V3 respectively are tuning assumptions. This is additional noise on top of any existing source noise. Auto scales gain by ISO/100 within 0.5–8. Low fixes gain at 0.5 and High at 8. Noise Off disables all three noise terms while retaining colour, saturation and quantization.

The noise seed comes from sampled source bytes. Original pixel coordinates and band origins keep noise stable across edits, subsampling and export. Full RGB needs one width-sized array for the column pattern. The existing high-ISO chroma filter still runs later. Preview sharpening, CFA interpolation and compression can make the visible texture differ from full resolution. Neither profile changes pixel dimensions or reproduces the original sensor’s spectral response, physical pixel geometry or exact measured noise.

Tests cover both profiles at native and preview coordinates, including band boundaries in all orientations. The 12 MP export test uses V3 and the 50 MP test uses F828. The CC0 R1 Standard render matched the previous image pixel-for-pixel with simulation off. These checks validate implementation behaviour. They do not measure a match to controlled F828 or V3 RAW pairs.

## Virtual camera and colour validation

**Profile** follows the two-illuminant approach in [Adobe DNG 1.6, chapter 6](https://paulbourke.org/dataformats/dng/dng_spec_1_6_0_0.pdf#page=85). Mamimi estimates the white from AsShotNeutral and inverse ColorMatrix, iterates McCamy CCT, and interpolates matrices in reciprocal temperature. With a ForwardMatrix, white-balanced values go to D50 and then D65. Otherwise the inverse matrix takes unbalanced camera values and Bradford adapts the inferred white to D65. Unsupported illuminants fall back to the first available matrix. This is a three-channel approximation. The profile path now accounts for AnalogBalance and signature-compatible CameraCalibration matrices when estimating the scene white and converting to reference-camera space. Third illuminants and gain maps remain unmodelled. Legacy restores the original conversion.

**Exposure** follows [Sony’s definitions of multi-segment, centre-weighted and spot metering](https://www.sony.com/electronics/support/compact-cameras-dsc-rx-series/dsc-rx1rm3/articles/00007679). The 7 × 5 grid, spatial weights, shadow floor and highlight penalty are estimates. Multi averages within zones before combining log brightness. Center uses smooth weighting and Spot uses a central ellipse covering about 2% of the frame. BaselineExposure scales the linear input to the meter, and only the resulting gain is applied. DNG metering excludes margins outside the active/default crop without trimming export. Multi applies a quarter of its EV adjustment on native SR2 because the original capture is already metered. Original retains the earlier DNG mean-based gain and native SR2 exposure. Post-capture gain cannot undo sensor clipping.

**Optics and sampling** operate in linear RGB. Zoom and Compact have increasing levels of radial shading, off-axis softness and opposite lateral red/blue shifts. Optical strengths are artistic estimates without lens chart calibration. Mosaic projects one filter per site, clips and quantizes its noisy reading, then uses bilinear reconstruction before the sensor inverse. The simulated phases are RG/GB for V3 and RG/EB for F828. These layouts are modelling choices. The lattice follows the rendered resolution, so fine aliasing and noise differ between proxy and export. The lens and mosaic each need a temporary float plane at band size during export. Two extra halo rows keep reconstruction continuous. No full-frame floating point plane is added to export.

### Camera checks

RGB patch MAE in code values (0–255), lower is closer to the embedded R1 JPEG. Each column enables one option against the same baseline. The R1 shots were used during development, including tuning the strength of Multi.

| R1 scene | Original | Multi | Zoom | F828 mosaic Auto | V3 mosaic Auto |
| --- | ---: | ---: | ---: | ---: | ---: |
| Real, flower | 3.44 | 3.08 | 4.00 | 4.41 | 5.02 |
| Standard, tree | 1.60 | 2.08 | 1.95 | 1.78 | 1.95 |

The native files already contain lens effects. Layering the simulations made both matches worse, so lens and CCD remain off by default. On the F828 camera preview, squaring normalized JPEG codes as a rough linearization and re-sampling with noise disabled gave mean absolute RGB changes of 0.00225 for Full RGB and 0.03043 for Mosaic on a 0–1 scale. This measures added processing on real texture. It cannot establish fidelity to the original CCD or demosaicer. The most useful next validation would be matched RAW and full-size JPEG captures with flat grey patches and slanted edges at multiple ISOs and focal lengths.

Host export tests used Zoom, Multi and Mosaic on both S24 Ultra Expert RAW files. The 12 MP file used V3 (+3 EV baseline, second profile weight 0.271, gain 17.885×) and the 50 MP file used F828 (+2 EV, weight 0.280, gain 8.567×). Oriented JPEG dimensions were 3000 × 4000 and 6112 × 8152. Tests also compare Compact band output against whole-frame pixels with simulated ISO 1600 for all EXIF orientations. No physical S26 Ultra was connected for memory or timing measurements.

## Galaxy S26 Ultra main camera

A private 12 MP capture at ISO 10 includes a full-resolution Samsung JPEG and a 12-bit linear lossless JPEG DNG. The camera records a 6.5 mm focal length, zero BaselineExposure and two matching diagonal calibration matrices. The red and blue factors (0.978516 and 0.984375) affect the inferred illuminant. In the ForwardMatrix path the diagonal scale cancels during reference white normalization. Applying it again as a colour cast would double-count it. See [DNG camera-space mapping](https://www.kronometric.org/phot/processing/DNG/dng_spec_1.4.0.0.pdf#page=80).

The experimental S26 meter uses a fixed −⅓ EV offset from recorded exposure. It avoids driving a scene with large bright areas toward middle grey. The offset was selected by comparing exposure candidates with the embedded JPEG while retaining the R1 Standard curve. It is available for Galaxy S26 Ultra 4000 × 3000 12-bit linear lossless JPEG DNGs at 6.5 mm with zero BaselineExposure and no flash. Original restores the mean-based meter. Other formats and lenses keep their existing metering choices.

The private fixture can be passed locally as -Pmamimi.s26=<absolute-path>. S26CalibrationTest uses that specific file’s JPEG offsets. It compares 60 × 80 patch luminances at proxy resolution and exports the complete sensor image. The app itself uses no fixture offsets, reference pixels or private sample files.

The full-size Samsung JPEG and Mamimi exports were rotated upright and averaged into 60 × 80 blocks of 50 × 50 pixels, rounding each channel to 8 bits. Luma uses 0.2126 R + 0.7152 G + 0.0722 B on encoded values.

| Metric (0–255) | Previous Standard | S26 + Standard | Samsung reference |
| --- | ---: | ---: | ---: |
| Mean luma | 89.99 | 131.48 | 130.14 |
| Mean absolute luma error | 40.16 | 2.13 | — |
| Mean absolute RGB error | 40.68 | 2.27 | — |
| 95th percentile luma | 183.72 | 236.37 | 238.72 |

The gain changed from 0.3812 to 0.7937. Correcting the profile moved the weight of the second illuminant from 0.2034 to 0.2083. The improvement is primarily exposure. The proxy test measured 40.01 → 2.22 luma error. This single shot was used to set the exposure offset, so these are calibration results, not independent validation of Sony colour, camera noise, other lighting or other ISO settings.
