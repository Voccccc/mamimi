package com.mamimi.app

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Launches the real [MainActivity] under Robolectric, exercises the bundled CC0 Galaxy DNG through
 * the asset -> DNG parser -> lossless JPEG decoder -> DNG pipeline -> Bitmap path, checks a control
 * re-render, and writes screenshots under app/screenshots/.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MamimiUiScreenshotTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test(timeout = 180_000)
    fun launchLoadGalaxySampleRenderChangeControlAndCaptureScreenshots() {
        // 1. Initial DNG/RAW placeholder screen.
        compose.waitForIdle()
        compose.onNodeWithText("Mamimi").assertExists()
        compose.onNodeWithText("LOAD SAMPLE DNG").assertExists()
        compose.onNodeWithText("IMPORT DNG / RAW").assertExists()
        capture("mamimi_dng_initial.png")

        // 2. Load the bundled Galaxy DNG and wait for the lossless JPEG decode + render.
        compose.onNodeWithText("LOAD SAMPLE DNG").performClick()
        compose.waitUntil(timeoutMillis = 120_000) {
            compose.onAllNodesWithText("PROXY 1824×1368").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithText("Galaxy S23 Ultra", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        compose.onNodeWithText("Galaxy S23 Ultra · 3648×2736 · 12-BIT · LINEAR DNG").assertExists()
        compose.onNodeWithText("AS SHOT (DNG)").assertExists()
        capture("mamimi_dng_loaded.png")
        compose.onNodeWithText("F828").performScrollTo().performClick()
        compose.onNodeWithText("F828").assertIsSelected()
        compose.onNodeWithText("HIGH").performScrollTo().performClick()
        compose.onNodeWithText("HIGH").assertIsSelected()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithText("READY ·", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        capture("mamimi_dng_ccd.png")
        for (label in listOf("MOSAIC","ZOOM","MULTI","LEGACY","PROFILE")) {
            val section = when (label) {
                "MOSAIC" -> "CCD NOISE"
                "ZOOM" -> "METERING"
                "MULTI" -> "DNG COLOUR"
                else -> "WHITE BALANCE"
            }
            compose.onNodeWithText(section).performScrollTo()
            compose.onNodeWithText(label).performScrollTo().performClick()
            compose.onNodeWithText(label).assertIsSelected()
            compose.waitUntil(60_000) {
                compose.onAllNodesWithText("READY ·", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        capture("mamimi_capture.png")

        // 3. Change a look control and wait for the cached-image re-render to settle.
        compose.onNodeWithText("PICTURE EFFECT").performScrollTo()
        compose.onNodeWithText("VIVID").performScrollTo().performClick()
        compose.onNodeWithText("VIVID").assertIsSelected()
        compose.waitUntil(timeoutMillis = 60_000) {
            compose.onAllNodesWithText("DEVELOPING", substring = true).fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodesWithText("READY ·", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        capture("mamimi_dng_vivid.png")
        compose.onNodeWithContentDescription("Developed DNG/RAW image", substring = true).performClick()
        compose.onNodeWithContentDescription("Full screen preview").performClick()
        compose.onNodeWithText("RESET LOOK").performScrollTo().performClick()
        compose.onNodeWithText("STD").assertIsSelected()
        compose.onNodeWithContentDescription("OFF CCD simulation").assertIsSelected()
        compose.onNodeWithText("FULL SIZE · 3648×2736 · JPEG Q94").assertExists()
        val vm = androidx.lifecycle.ViewModelProvider(compose.activity)[MamimiViewModel::class.java]
        compose.waitUntil(60_000) {
            compose.onAllNodesWithText("READY ·", substring = true).fetchSemanticsNodes().isNotEmpty() &&
                vm.uiState.value.canExport
        }
        val target = File.createTempFile("sample-export", ".jpg", compose.activity.cacheDir)
        try {
            compose.runOnIdle { vm.onExportUriSelected(android.net.Uri.fromFile(target), target.name) }
            compose.waitUntil(90_000) {
                compose.onAllNodesWithText("DEVELOPING", substring = true).fetchSemanticsNodes().isEmpty() &&
                    vm.uiState.value.exportState !is ExportState.Saving
            }
            val result = vm.uiState.value.exportState
            assertTrue("Export failed: $result", result is ExportState.Success)
            val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(target.path, options)
            assertTrue(options.outWidth == 3648 && options.outHeight == 2736)
        } finally {
            target.delete()
        }
    }

    @Test(timeout = 180_000)
    @Config(sdk = [34], qualifiers = "w891dp-h411dp-land-xxhdpi")
    fun landscapeKeepsPreviewBesideAdjustments() {
        compose.onNodeWithText("LOAD SAMPLE DNG").performClick()
        compose.waitUntil(timeoutMillis = 120_000) {
            compose.onAllNodesWithText("PROXY 1824×1368").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("SATURATION").performScrollTo()
        val preview = compose.onNodeWithText("PROXY 1824×1368").fetchSemanticsNode().boundsInRoot
        val control = compose.onNodeWithText("SATURATION").fetchSemanticsNode().boundsInRoot
        assertTrue(preview.width > 0 && control.width > 0 && preview.right < control.left)
        capture("mamimi_dng_landscape.png")
    }

    private fun capture(fileName: String) {
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        assertTrue("activity window must be laid out", view.width > 0 && view.height > 0)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        // Sample across the viewfinder and buttons even on the sparse welcome screen.
        val distinct = (0 until 32 * 32).map { index ->
            bitmap.getPixel(
                (bitmap.width * (index % 32 + 0.5f) / 32f).toInt().coerceIn(0, bitmap.width - 1),
                (bitmap.height * (index / 32 + 0.5f) / 32f).toInt().coerceIn(0, bitmap.height - 1)
            )
        }.distinct()
        assertTrue("screen rendered only one flat colour", distinct.size > 2)

        val target = File(System.getProperty("user.dir"), "screenshots/$fileName")
        target.parentFile?.mkdirs()
        FileOutputStream(target).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("SCREENSHOT ${target.absolutePath}")
    }
}
