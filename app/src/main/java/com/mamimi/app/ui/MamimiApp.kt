package com.mamimi.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mamimi.app.ExportState
import com.mamimi.app.MamimiViewModel
import com.mamimi.app.UiState
import com.mamimi.app.isp.IspSettings
import com.mamimi.app.isp.PictureEffect
import com.mamimi.app.isp.CcdSensor
import com.mamimi.app.isp.CcdNoise
import com.mamimi.app.isp.Lens
import com.mamimi.app.isp.Meter
import com.mamimi.app.isp.R1ColorMode
import com.mamimi.app.isp.WbPreset

@Composable
fun MamimiApp(viewModel: MamimiViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var pendingExportName by rememberSaveable { mutableStateOf("MAMIMI_DNG.jpg") }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.loadUri(uri)
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) { uri ->
        viewModel.onExportUriSelected(uri, pendingExportName)
    }

    MamimiScreen(
        state = state,
        onLoadSample = viewModel::loadSample,
        onImport = { importLauncher.launch(arrayOf("*/*")) },
        onSelectWb = viewModel::selectWb,
        onSelectColorMode = viewModel::selectColorMode,
        onSharpness = viewModel::setSharpness,
        onContrast = viewModel::setContrast,
        onSaturation = viewModel::setSaturation,
        onSensor = viewModel::selectSensor,
        onNoise = viewModel::selectNoise,
        onCapture = viewModel::changeCapture,
        onEffect = viewModel::selectEffect,
        onReset = viewModel::resetLook,
        onExport = {
            val name = viewModel.suggestedExportName()
            pendingExportName = name
            exportLauncher.launch(name)
        }
    )
}

@Composable
fun MamimiScreen(
    state: UiState,
    onLoadSample: () -> Unit,
    onImport: () -> Unit,
    onSelectWb: (WbPreset) -> Unit,
    onSelectColorMode: (R1ColorMode) -> Unit,
    onSharpness: (Int) -> Unit,
    onContrast: (Int) -> Unit,
    onSaturation: (Int) -> Unit,
    onSensor: (CcdSensor) -> Unit,
    onNoise: (CcdNoise) -> Unit,
    onCapture: ((IspSettings) -> IspSettings) -> Unit,
    onEffect: (PictureEffect) -> Unit,
    onReset: () -> Unit,
    onExport: () -> Unit
) {
    val palette = MamimiPalette
    var expanded by rememberSaveable(state.sourceName) { mutableStateOf(false) }
    val editorScroll = rememberScrollState()
    val preview = state.preview
    if (expanded && preview != null) {
        BackHandler { expanded = false }
        Image(
            bitmap = preview.asImageBitmap(),
            contentDescription = "Full screen preview",
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize().background(Color.Black)
                .clickable(onClickLabel = "Close preview") { expanded = false }
                .windowInsetsPadding(WindowInsets.safeDrawing)
        )
        return
    }
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.Charcoal)
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        val wide = maxWidth > maxHeight && maxWidth >= 600.dp
        val landing = !state.hasRaw && !state.isLoading && state.error == null
        val centerLanding = landing && maxHeight >= 600.dp
        val previewLimit = maxHeight * if (centerLanding) 0.48f else 0.39f
        val editor: @Composable (Modifier) -> Unit = { modifier ->
            Column(
                modifier.verticalScroll(editorScroll).padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (wide) Header()
                ActionRow(state, onLoadSample, onImport, onExport)
                if (state.hasRaw || state.isLoading || state.error != null) MetadataBlock(state)
                if (state.hasRaw) {
                    ExportStatusLine(state.exportState, state.fullSize)
                    ControlsCard(
                        state, onSelectWb, onSelectColorMode, onSharpness, onContrast,
                        onSaturation, onSensor, onNoise, onCapture, onEffect
                    )
                    DarkroomButton(
                        text = "RESET LOOK",
                        filled = false,
                        enabled = state.controlsEnabled && state.settings != IspSettings(colorMode = state.sourceMode, meter = state.sourceMeter),
                        onClick = onReset,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                HonestyNote()
                Footer()
            }
        }
        if (wide) {
            Row(Modifier.fillMaxSize().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Viewfinder(state, Modifier.weight(1f)) { expanded = true }
                editor(Modifier.width((this@BoxWithConstraints.maxWidth * 0.46f).coerceIn(308.dp, 440.dp)))
            }
        } else {
            Column(Modifier.align(Alignment.TopCenter).widthIn(max = 640.dp)
                .fillMaxSize().padding(horizontal = 16.dp),
                verticalArrangement = if (centerLanding) Arrangement.Center else Arrangement.Top
            ) {
                if (this@BoxWithConstraints.maxHeight >= 540.dp) Header()
                Viewfinder(state, Modifier.heightIn(max = previewLimit)) { expanded = true }
                editor(Modifier.weight(1f, fill = !centerLanding).fillMaxWidth())
            }
        }
    }
}

@Composable
private fun Header() {
    val palette = MamimiPalette
    Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text("Mamimi", color = palette.Cream, fontFamily = FontFamily.Serif,
            fontSize = 34.sp, letterSpacing = 1.sp)
        Text("CYBER-SHOT / RAW", style = MonoEyebrow, color = palette.BurntOrange)
    }
}

@Composable
private fun Viewfinder(state: UiState, modifier: Modifier, onExpand: () -> Unit) {
    val palette = MamimiPalette
    val bitmap = state.preview
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(4f / 3f)
            .background(palette.Viewfinder)
            .border(1.dp, palette.CreamMuted)
    ) {
        if (bitmap != null) {
            val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
            Image(
                bitmap = imageBitmap,
                contentDescription = "Developed DNG/RAW image, proxy ${state.previewWidth} by ${state.previewHeight}",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().clickable(onClickLabel = "Enlarge preview", onClick = onExpand)
            )
            ViewfinderCornerMarks()
            Text(
                "TAP TO ENLARGE",
                style = MonoTiny.copy(color = palette.Cream),
                modifier = Modifier.align(Alignment.BottomStart).padding(10.dp)
                    .background(palette.Charcoal.copy(alpha = 0.8f))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(10.dp)
                    .background(palette.Charcoal.copy(alpha = 0.80f), RoundedCornerShape(2.dp))
                    .border(1.dp, palette.Hairline, RoundedCornerShape(2.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = "PROXY ${state.previewWidth}×${state.previewHeight}",
                    style = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        letterSpacing = 1.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.Cream
                    )
                )
            }
        } else {
            ViewfinderThirdsGrid()
            ViewfinderCornerMarks()
            Column(
                modifier = Modifier.align(Alignment.Center)
                    .background(palette.Viewfinder)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (state.isLoading || state.isRendering) {
                    Text(
                        text = if (state.isLoading) "READING RAW…" else "DEVELOPING…",
                        style = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            letterSpacing = 2.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = palette.BurntOrange
                        )
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = state.sourceName ?: "DNG / RAW FILE",
                        style = TextStyle(
                            fontFamily = FontFamily.Serif,
                            fontSize = 14.sp,
                            color = palette.CreamMuted
                        ),
                        textAlign = TextAlign.Center
                    )
                } else {
                    if (LocalConfiguration.current.screenHeightDp >= 600) {
                        ApertureMark()
                        Spacer(Modifier.height(20.dp))
                    }
                    Text(
                        text = "OPEN A RAW PHOTO",
                        style = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            letterSpacing = 2.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = palette.Cream
                        )
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Choose a DNG or try the sample below.",
                        style = TextStyle(
                            fontFamily = FontFamily.Serif,
                            fontSize = 14.sp,
                            color = palette.CreamMuted
                        ),
                        textAlign = TextAlign.Center
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "PRO MODE  /  EXPERT RAW 12 & 50 MP  /  SR2",
                    style = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        letterSpacing = 0.8.sp,
                        color = palette.CreamDim
                    ),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun ApertureMark() {
    val palette = MamimiPalette
    Canvas(Modifier.size(72.dp)) {
        val radius = size.minDimension / 2
        drawCircle(palette.Hairline, style = Stroke(1.dp.toPx()))
        drawCircle(palette.BurntOrange, radius * 0.86f)
        repeat(6) { index ->
            rotate(index * 60f) {
                drawLine(
                    palette.Viewfinder,
                    center + Offset(-radius * 0.18f, -radius * 0.31f),
                    center + Offset(radius * 0.82f, -radius * 0.31f),
                    strokeWidth = 2.dp.toPx()
                )
            }
        }
        drawCircle(palette.Viewfinder, radius * 0.35f)
    }
}

@Composable
private fun ViewfinderThirdsGrid() {
    val lineColor = MamimiPalette.Cream.copy(alpha = 0.13f)
    Canvas(modifier = Modifier.fillMaxSize()) {
        val stroke = 1.dp.toPx()
        for (i in 1..2) {
            val x = size.width * i / 3f
            val y = size.height * i / 3f
            drawLine(lineColor, Offset(x, 0f), Offset(x, size.height), stroke)
            drawLine(lineColor, Offset(0f, y), Offset(size.width, y), stroke)
        }
    }
}

@Composable
private fun ViewfinderCornerMarks() {
    val markColor = MamimiPalette.Cream.copy(alpha = 0.78f)
    Canvas(modifier = Modifier.fillMaxSize()) {
        val inset = 7.dp.toPx()
        val length = 13.dp.toPx()
        val stroke = 1.5.dp.toPx()
        val w = size.width
        val h = size.height
        // top-left
        drawLine(markColor, Offset(inset, inset), Offset(inset + length, inset), stroke)
        drawLine(markColor, Offset(inset, inset), Offset(inset, inset + length), stroke)
        // top-right
        drawLine(markColor, Offset(w - inset, inset), Offset(w - inset - length, inset), stroke)
        drawLine(markColor, Offset(w - inset, inset), Offset(w - inset, inset + length), stroke)
        // bottom-left
        drawLine(markColor, Offset(inset, h - inset), Offset(inset + length, h - inset), stroke)
        drawLine(markColor, Offset(inset, h - inset), Offset(inset, h - inset - length), stroke)
        // bottom-right
        drawLine(markColor, Offset(w - inset, h - inset), Offset(w - inset - length, h - inset), stroke)
        drawLine(markColor, Offset(w - inset, h - inset), Offset(w - inset, h - inset - length), stroke)
    }
}

@Composable
private fun MetadataBlock(state: UiState) {
    val palette = MamimiPalette
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = state.metaSummary, style = MonoMeta)
        Spacer(Modifier.height(3.dp))
        val sourceLine = if (state.sourceName != null) {
            if (state.hasRaw) "${state.sourceName} · ${state.rawSummary}"
            else state.sourceName
        } else {
            "NO SOURCE LOADED"
        }
        Text(
            text = sourceLine,
            style = MonoMeta.copy(fontSize = 9.sp, color = palette.CreamDim)
        )
        Spacer(Modifier.height(6.dp))

        val (statusText, statusColor) = when {
            state.isLoading -> "LOADING RAW…" to palette.BurntOrange
            state.isRendering -> "DEVELOPING IMAGE… · PREVIEW SIZE" to palette.BurntOrange
            state.hasRaw && state.preview != null ->
                "READY · ${state.previewWidth}×${state.previewHeight} · ${state.renderTimeMs} MS" to palette.CreamMuted
            state.error != null -> "NO IMAGE LOADED" to palette.BurntOrange
            else -> "STANDBY · AWAITING RAW" to palette.CreamMuted
        }
        Text(
            text = statusText,
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 1.0.sp,
                fontWeight = FontWeight.Medium,
                color = statusColor
            )
        )

        val error = state.error
        if (error != null) {
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.BurntOrange.copy(alpha = 0.10f), RoundedCornerShape(3.dp))
                    .border(1.dp, palette.BurntOrange.copy(alpha = 0.75f), RoundedCornerShape(3.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text(
                    text = "ERROR · $error",
                    style = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        letterSpacing = 0.5.sp,
                        lineHeight = 15.sp,
                        color = palette.BurntOrange
                    )
                )
            }
        }
    }
}

@Composable
private fun CaptureChoices(title: String, labels: List<String>, selected: Int, enabled: Boolean, choose: (Int) -> Unit) {
    SectionLabel(title)
    Spacer(Modifier.height(8.dp))
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        labels.forEachIndexed { index, label ->
            SelectChip(label, selected == index, enabled, "$title $label", { choose(index) })
        }
    }
}

@Composable
private fun ControlsCard(
    state: UiState,
    onSelectWb: (WbPreset) -> Unit,
    onSelectColorMode: (R1ColorMode) -> Unit,
    onSharpness: (Int) -> Unit,
    onContrast: (Int) -> Unit,
    onSaturation: (Int) -> Unit,
    onSensor: (CcdSensor) -> Unit,
    onNoise: (CcdNoise) -> Unit,
    onCapture: ((IspSettings) -> IspSettings) -> Unit,
    onEffect: (PictureEffect) -> Unit
) {
    val enabled = state.controlsEnabled
    val dim = if (enabled) 1f else 0.42f
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedPanel {
            SectionLabel("CCD SENSOR")
            Spacer(Modifier.height(8.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CcdSensor.entries.forEach { sensor ->
                    SelectChip(sensor.label, state.settings.sensor == sensor, enabled,
                        "${sensor.label} CCD simulation", { onSensor(sensor) })
                }
            }
            val sensor = state.settings.sensor
            if (sensor != CcdSensor.OFF) {
                Spacer(Modifier.height(8.dp))
                Text(
                    if (sensor == CcdSensor.F828) "Four-colour CCD · simulated emerald channel"
                    else "Three-colour CCD · stronger grain",
                    style = MonoMeta
                )
                Spacer(Modifier.height(14.dp))
                CaptureChoices("CCD SAMPLING", listOf("FULL RGB", "MOSAIC"), if (state.settings.mosaic) 1 else 0, enabled) { index ->
                    onCapture { it.copy(mosaic = index == 1) }
                }
                Spacer(Modifier.height(14.dp))
                SectionLabel("CCD NOISE")
                Spacer(Modifier.height(8.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CcdNoise.entries.forEach { noise ->
                        SelectChip(noise.label, state.settings.noise == noise, enabled,
                            "${noise.label} CCD noise", { onNoise(noise) })
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("Auto follows ISO. Off keeps the CCD colour.", style = MonoMeta)
            }
        }
        OutlinedPanel {
            CaptureChoices("VIRTUAL LENS", Lens.entries.map { it.label }, state.settings.lens.ordinal, enabled) { index ->
                onCapture { it.copy(lens = Lens.entries[index]) }
            }
            Spacer(Modifier.height(14.dp))
            val meters = if (state.sourceMeter == Meter.S26) listOf(Meter.S26, Meter.ORIGINAL, Meter.MULTI, Meter.CENTER, Meter.SPOT)
                else Meter.entries.filterNot { it == Meter.S26 }
            CaptureChoices("METERING", meters.map { it.label }, meters.indexOf(state.settings.meter), enabled) { index ->
                onCapture { it.copy(meter = meters[index]) }
            }
            if (state.settings.meter == Meter.S26) {
                Spacer(Modifier.height(8.dp))
                Text("S26 Ultra · as shot −⅓ EV · experimental", style = MonoMeta)
            }
            if (state.isDng) {
                Spacer(Modifier.height(14.dp))
                CaptureChoices("DNG COLOUR", listOf("PROFILE", "LEGACY"), if (state.settings.legacyColour) 1 else 0, enabled) { index ->
                    onCapture { it.copy(legacyColour = index == 1) }
                }
            }
        }
        OutlinedPanel {
            SectionLabel("WHITE BALANCE")
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .alpha(dim),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (state.isDng) {
                    StaticSelectedChip(
                        label = "AS SHOT (DNG)",
                        description = "AS SHOT (DNG) camera white balance, fixed for DNG"
                    )
                } else {
                    WbPreset.entries.forEach { preset ->
                        SelectChip(
                            label = preset.label,
                            selected = state.settings.wb == preset,
                            enabled = enabled,
                            description = "${preset.label} white balance preset",
                            onClick = { onSelectWb(preset) }
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            SectionLabel("COLOUR")
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()).alpha(dim),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                R1ColorMode.entries.forEach { mode ->
                    SelectChip(
                        label = mode.label,
                        selected = state.settings.colorMode == mode,
                        enabled = enabled,
                        description = "${mode.label} colour mode",
                        onClick = { onSelectColorMode(mode) }
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            SectionLabel("PICTURE EFFECT")
            Spacer(Modifier.height(8.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PictureEffect.entries.forEach { effect ->
                    SelectChip(effect.label, state.settings.effect == effect, enabled,
                        "${effect.label} picture effect", { onEffect(effect) })
                }
            }
        }
        OutlinedPanel {
            LevelRow(
                label = "SHARPNESS",
                value = state.settings.sharpness,
                enabled = enabled,
                name = "Sharpness",
                onChange = onSharpness
            )
            Spacer(Modifier.height(10.dp))
            LevelRow(
                label = "CONTRAST",
                value = if (state.flashFired && state.settings.contrast == 2) 0 else state.settings.contrast,
                enabled = enabled,
                name = "Contrast",
                onChange = onContrast
            )
            Spacer(Modifier.height(8.dp))
            SelectChip(
                label = if (state.flashFired) "A.G.C.S.  /  FLASH BYPASS" else "A.G.C.S.  /  AUTO CONTRAST",
                selected = state.settings.contrast == 2 && !state.flashFired,
                enabled = enabled && !state.flashFired,
                description = "Automatic gradation, bypassed for flash photos",
                onClick = { onContrast(if (state.settings.contrast == 2) 0 else 2) }
            )
            Spacer(Modifier.height(10.dp))
            LevelRow(
                label = "SATURATION",
                value = state.settings.saturation,
                enabled = enabled && state.settings.effect == PictureEffect.OFF,
                name = "Saturation",
                onChange = onSaturation
            )
        }
    }
}

@Composable
private fun OutlinedPanel(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = MamimiPalette
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.Panel, RoundedCornerShape(4.dp))
            .border(1.dp, palette.Hairline, RoundedCornerShape(4.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        content = content
    )
}

@Composable
private fun SectionLabel(text: String) {
    Text(text = text, style = MonoLabel)
}

@Composable
private fun SelectChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = MamimiPalette
    val shape = RoundedCornerShape(3.dp)
    val background = if (selected) palette.BurntOrange else Color.Transparent
    val border = BorderStroke(1.dp, if (selected) palette.BurntOrange else palette.Cream.copy(alpha = 0.55f))
    val textColor = if (selected) palette.Charcoal else palette.Cream
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 44.dp, minHeight = 42.dp)
            .clip(shape)
            .background(background)
            .border(border, shape)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick
            )
            .semantics(mergeDescendants = true) { contentDescription = description }
            .padding(horizontal = 11.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 1.sp,
                fontWeight = FontWeight.SemiBold,
                color = textColor
            ),
            maxLines = 1
        )
    }
}

@Composable
private fun StaticSelectedChip(label: String, description: String) {
    val palette = MamimiPalette
    val shape = RoundedCornerShape(3.dp)
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 44.dp, minHeight = 42.dp)
            .clip(shape)
            .background(palette.BurntOrange)
            .border(BorderStroke(1.dp, palette.BurntOrange), shape)
            .semantics(mergeDescendants = true) { contentDescription = description }
            .padding(horizontal = 11.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 1.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.Charcoal
            ),
            maxLines = 1
        )
    }
}

@Composable
private fun LevelRow(
    label: String,
    value: Int,
    enabled: Boolean,
    name: String,
    onChange: (Int) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.42f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MonoLabel,
            modifier = Modifier.weight(1f)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            LevelButton(
                label = "−",
                selected = value == -1,
                enabled = enabled,
                description = "$name minus",
                onClick = { onChange(-1) }
            )
            LevelButton(
                label = "0",
                selected = value == 0,
                enabled = enabled,
                description = "$name neutral",
                onClick = { onChange(0) }
            )
            LevelButton(
                label = "+",
                selected = value == 1,
                enabled = enabled,
                description = "$name plus",
                onClick = { onChange(1) }
            )
        }
    }
}

@Composable
private fun LevelButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    description: String,
    onClick: () -> Unit
) {
    val palette = MamimiPalette
    val shape = RoundedCornerShape(3.dp)
    val background = if (selected) palette.BurntOrange else Color.Transparent
    val border = BorderStroke(1.dp, if (selected) palette.BurntOrange else palette.Cream.copy(alpha = 0.55f))
    val textColor = if (selected) palette.Charcoal else palette.Cream
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(shape)
            .background(background)
            .border(border, shape)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick
            )
            .semantics(mergeDescendants = true) { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = textColor
            )
        )
    }
}

@Composable
private fun ActionRow(
    state: UiState,
    onLoadSample: () -> Unit,
    onImport: () -> Unit,
    onExport: () -> Unit
) {
    if (!state.hasRaw) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DarkroomButton(
                text = "LOAD SAMPLE DNG",
                filled = false,
                enabled = !state.isLoading && state.exportState !is ExportState.Saving,
                onClick = onLoadSample,
                modifier = Modifier.weight(1f)
            )
            DarkroomButton(
                text = "IMPORT DNG / RAW",
                filled = true,
                enabled = !state.isLoading && state.exportState !is ExportState.Saving,
                onClick = onImport,
                modifier = Modifier.weight(1f)
            )
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DarkroomButton(
                text = "EXPORT JPEG",
                filled = true,
                enabled = state.canExport,
                onClick = onExport,
                modifier = Modifier.weight(1f)
            )
            DarkroomButton(
                text = "LOAD SAMPLE",
                filled = false,
                enabled = !state.isLoading && state.exportState !is ExportState.Saving,
                onClick = onLoadSample,
                modifier = Modifier.weight(1f)
            )
            DarkroomButton(
                text = "OPEN DNG",
                filled = false,
                enabled = !state.isLoading && state.exportState !is ExportState.Saving,
                onClick = onImport,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun DarkroomButton(
    text: String,
    filled: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = MamimiPalette
    val shape = RoundedCornerShape(3.dp)
    val background = if (filled) palette.BurntOrange else Color.Transparent
    val borderColor = if (filled) palette.BurntOrange else palette.Cream.copy(alpha = 0.65f)
    val textColor = if (filled) palette.Charcoal else palette.Cream
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else 0.4f)
            .clip(shape)
            .background(background)
            .border(1.dp, borderColor, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {},
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 0.7.sp,
                fontWeight = FontWeight.Bold,
                color = textColor
            ),
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun ExportStatusLine(exportState: ExportState, fullSize: Pair<Int, Int>?) {
    val palette = MamimiPalette
    val (text, color) = when (exportState) {
        ExportState.Idle -> (fullSize?.let { (w, h) -> "FULL SIZE · ${w}×${h} · JPEG Q94" }
            ?: "EXPORT · JPEG Q94 · PREVIEW SIZE") to palette.CreamMuted
        ExportState.Saving -> (fullSize?.let { (w, h) -> "DEVELOPING ${w}×${h} JPEG…" }
            ?: "SAVING JPEG…") to palette.BurntOrange
        is ExportState.Success ->
            "SAVED · ${exportState.fileName} · ${exportState.width}×${exportState.height}" to palette.Sage
        is ExportState.Error -> "EXPORT FAILED · ${exportState.message}" to palette.BurntOrange
    }
    Text(
        text = text,
        style = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.6.sp,
            lineHeight = 15.sp,
            color = color
        )
    )
}

@Composable
private fun HonestyNote() {
    Text(
        textAlign = TextAlign.Center,
        text = "Sony SR2 profiles · Real Imaging Processor emulation incomplete.",
        style = MonoTiny,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun Footer() {
    val palette = MamimiPalette
    Text(
        text = "SAMPLE / RAW.PIXLS.US #6758 (CC0)",
        style = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            letterSpacing = 0.4.sp,
            lineHeight = 14.sp,
            color = palette.CreamDim
        ),
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth()
    )
}
