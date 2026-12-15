// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.graphics.asAndroidBitmap
import io.github.gccammelli.pandy.PlatformUi
import io.github.gccammelli.pandy.studio.LocalPlatform
import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.gcode.GcodeParser
import io.github.gccammelli.pandy.studio.io.Stl
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.SliceOutcome
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import io.github.gccammelli.pandy.studio.studio.ViewMode
import io.github.gccammelli.pandy.ui.AppTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The plate editor: top bar, chips, object tools, quick settings and the preview panel (the 3D view itself is not asserted on). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlateScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val picked = mutableListOf<Pair<String, ByteArray>>()
    private val sliceCalls = mutableListOf<String>()
    private val files = studioTestProfiles.toMutableMap().apply {
        put("profiles/BBL/process/std.json", """{"type":"process","name":"0.20mm Standard @BBL X1C","instantiation":"true","layer_height":"0.2","wall_loops":"2","enable_support":"0",
            "sparse_infill_density":"15%","support_type":"tree(auto)","compatible_printers":["Bambu Lab X1 Carbon 0.4 nozzle","Bambu Lab A1 mini 0.4 nozzle"]}""")
        put("pandy/schema.json", """{"wall_loops":{"type":"coInt","label":"Wall loops","min":1.0,"max":20.0},"sparse_infill_density":{"type":"coPercent","label":"Infill density"}}""")
    }
    private val host = object : Platform by StudioTestHost(files) {
        override suspend fun pickModels() = picked.toList().also { picked.clear() }
        override suspend fun slice(job: io.github.gccammelli.pandy.studio.slicer.SliceJob, onLog: (String) -> Unit): SliceRun {
            sliceCalls += job.process; error("engine unavailable")
        }
    }
    private val saved = mutableListOf<String>()
    private val ui = object : PlatformUi {
        override val appVersion = "test"
        override fun openUrl(url: String) = Unit
        override fun toast(message: String) = Unit
        override fun setDarkBars(dark: Boolean) = Unit
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Throwable?) -> Unit) { saved += name; done(null) }
        override fun openApp(androidPackage: String, storeUrl: String) = Unit
        override fun landscape(on: Boolean) = Unit
        override val canNotify = true
        override fun requestNotifications() = Unit
        override fun watchInBackground(on: Boolean) = Unit
        override fun pickImage(done: (ByteArray?) -> Unit) = done(null)
        override fun saveImage(jpeg: ByteArray, name: String, done: (Throwable?) -> Unit) = done(null)
    }
    private val studio = Studio(host, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)).also { runBlocking { it.load().join() } }
    private val nav = StudioNav()
    private val scene get() = studio.scene

    @Before @After fun clean() { StudioSession.reset(); StudioSession.notice = null }

    private fun show() = compose.setContent {
        CompositionLocalProvider(io.github.gccammelli.pandy.LocalPlatform provides ui, LocalPlatform provides host) { AppTheme { PlateScreen(studio, nav) } }
    }
    private fun text(t: String) = compose.onNodeWithText(t)

    /** Saves the screen for the pull request, when PANDY_FLOW_EVIDENCE names a folder. */
    private fun evidence(name: String) {
        val dir = System.getenv("PANDY_FLOW_EVIDENCE") ?: return
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bmp = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bmp))
            java.io.File(dir).apply { mkdirs() }.resolve("$name.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun aSliceThePluginIsTooOldForOffersTheUpdateOnThePlate() {
        cube()
        studio.state = SliceState.Failed(Studio.oldPluginNozzles(listOf("High Flow", "High Flow")), pluginUpdate = true)
        show()
        text("Update slicer").assertExists()
        text("Not now").performClick()
        assertEquals(SliceState.Idle, studio.state)
        studio.state = SliceState.Failed("Object too tall.")
        compose.waitForIdle()
        text("Update slicer").assertDoesNotExist() // another failure: just its message
        studio.state = SliceState.Failed(Studio.oldPluginNozzles(listOf("High Flow", "High Flow")), pluginUpdate = true)
        evidence("plate-too-old")
    }
    private fun cube() { studio.addSample("Mochi", Shapes.box(20f, 20f, 20f)) }
    private fun count(t: String) = compose.onAllNodesWithText(t, substring = true).fetchSemanticsNodes().size

    @Test fun anEmptyPlateInvitesAModelAndTheTopBarShowsPrinterQualityAndFilament() {
        picked += "Luna.stl" to Stl.writeBinary(Shapes.box(10f, 10f, 10f))
        show()
        text("The plate is empty").assertExists(); text("X1 Carbon 0.4").assertExists(); text("0.20mm Standard").assertExists(); text("PLA").assertExists()
        text("Slice").assertExists(); text("Preview").assertExists()
        text("Add a model").performClick()
        compose.waitUntil(5000) { scene.objects.isNotEmpty() }
        compose.runOnIdle { assertEquals(listOf("Luna"), scene.objects.map { it.name }) }
        text("The plate is empty").assertDoesNotExist()
    }

    @Test fun theChipsOpenTheirSheetsAndTheBackArrowLeavesThePlate() {
        nav.go(StudioScreen.Plate)
        show()
        text("X1 Carbon 0.4").performClick(); text("Printer").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        text("0.20mm Standard").performClick(); text("Quality").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        text("PLA").performClick(); text("Filament 1").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        compose.runOnIdle { assertEquals(StudioScreen.Plate, nav.current) }
    }

    @Test fun theBuildPlateChipOpensItsPickerAndChoosesCoolPlate() {
        show()
        text("Textured PEI").performScrollTo().performClick()
        text("Build plate").assertExists()
        text("Cool Plate").performClick()
        text("Cool").assertExists()
    }

    @Test fun theObjectPanelRotatesScalesTipsDuplicatesAndDeletes() {
        cube(); show()
        text("Mochi").assertExists(); text("20.0 × 20.0 × 20.0 mm").assertExists(); text("100%").assertExists()
        val o = scene.objects.single()
        text("+90° Z").performClick(); compose.runOnIdle { assertEquals(90f, o.rotZ) }
        text("−90° Z").performClick(); text("−90° Z").performClick(); compose.runOnIdle { assertEquals(-90f, o.rotZ) }
        text("Tip over").performClick(); compose.runOnIdle { assertEquals(90f, o.rotX) }
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).performSemanticsAction(SemanticsActions.SetProgress) { it(200f) }
        compose.runOnIdle { assertEquals(2f, o.scale.x, 0.01f) }
        text("200%").assertExists(); text("40.0 × 40.0 × 40.0 mm").assertExists()
        text("Reset").performClick()
        compose.runOnIdle { assertEquals(0f, o.rotX); assertEquals(0f, o.rotZ); assertEquals(1f, o.scale.x) }
        text("Duplicate").performClick(); compose.runOnIdle { assertEquals(2, scene.objects.size) }
        text("Delete").performScrollTo().performClick(); compose.runOnIdle { assertEquals(listOf(1L), scene.objects.map { it.id }); assertNull(scene.selected) }
        text("Add").assertExists() // back to the plate tools
    }

    @Test fun deselectingShowsThePlateToolsWhichArrangeAndClear() {
        cube(); studio.addSample("Robbie", Shapes.box(20f, 20f, 20f))
        show()
        text("Robbie").assertExists()
        compose.onNodeWithContentDescription("Deselect").performClick()
        text("Arrange").assertIsEnabled(); text("Clear").assertIsEnabled()
        scene.objects.forEach { it.x = 40f; it.y = 40f }
        text("Arrange").performClick()
        compose.runOnIdle {
            val a = scene.objects[0].worldBounds(); val b = scene.objects[1].worldBounds()
            assertTrue(a.max.x <= b.min.x || b.max.x <= a.min.x || a.max.y <= b.min.y || b.max.y <= a.min.y)
        }
        text("Clear").performClick()
        compose.runOnIdle { assertTrue(scene.objects.isEmpty()); assertNull(scene.selected) }
        text("Arrange").assertIsNotEnabled(); text("Clear").assertIsNotEnabled(); text("The plate is empty").assertExists()
    }

    @Test fun quickSettingsToggleSupportsAndEditInfillAndWalls() {
        cube(); scene.selected = null
        show()
        text("No supports").performClick()
        compose.runOnIdle { assertEquals(Setting.One("1"), studio.overrides["enable_support"]) }
        text("Supports: on").performClick()
        compose.runOnIdle { assertTrue(studio.overrides.isEmpty()) }
        text("Infill 15%").performClick(); text("Infill density").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        text("Walls 2").performClick(); text("Wall loops").assertExists(); compose.onNodeWithContentDescription("Close").performClick()
        text("Brim: auto_brim").assertExists()
        compose.runOnIdle { studio.set("wall_loops", Setting.One("3")) }
        text("All settings · 1 changed").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(StudioScreen.Settings(), nav.current) }
    }

    @Test fun theSettingsToolAndTheAddToolWork() {
        picked += "Luna.stl" to Stl.writeBinary(Shapes.box(10f, 10f, 10f))
        cube(); scene.selected = null
        show()
        text("Settings").performClick()
        compose.runOnIdle { assertEquals(StudioScreen.Settings(), nav.current) }
        text("Add").performClick()
        compose.waitUntil(5000) { scene.objects.size == 2 }
    }

    @Test fun objectsOutsideTheBedAreFlaggedAndBlockSlicing() {
        cube(); show()
        text("Slice").performClick()
        compose.waitUntil(5000) { sliceCalls.isNotEmpty() }
        compose.runOnIdle { assertEquals(listOf("0.20mm Standard @BBL X1C"), sliceCalls); assertEquals(SliceState.Failed("engine unavailable"), studio.state) }
        text("engine unavailable").assertExists()
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.runOnIdle { assertEquals(SliceState.Idle, studio.state) }
        compose.runOnIdle { scene.objects.single().x = 900f; scene.touch() }
        text("1 object is outside the printable area").assertExists()
        sliceCalls.clear(); text("Slice").performClick(); compose.runOnIdle { assertTrue(sliceCalls.isEmpty()) }
    }

    @Test fun aSlicingCardShowsProgressAndCancels() {
        cube(); show()
        studio.state = SliceState.Running("Generating walls", .4f)
        text("Generating walls").assertExists(); text("Slicing").assertExists()
        text("Cancel").performClick()
        compose.runOnIdle { assertEquals(SliceState.Idle, studio.state) }
        text("Generating walls").assertDoesNotExist()
    }

    @Test fun aNoticeFromOpeningFilesCanBeDismissed() {
        cube(); StudioSession.notice = "Couldn't open broken.stl: bad file"
        show()
        text("Couldn't open broken.stl: bad file").assertExists()
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.runOnIdle { assertNull(StudioSession.notice) }
    }

    private val gcode = "; total estimated time: 1h 41m 21s\n; total filament length [mm] : 3716.44\n; total filament weight [g] : 11.17\nM83\n" +
        "; CHANGE_LAYER\n; Z_HEIGHT: 0.2\n; FEATURE: Outer wall\nG1 X1 Y0 Z0.2 E0.5\n; FEATURE: Sparse infill\nG1 X2 Y0 E0.5\n; CHANGE_LAYER\n; Z_HEIGHT: 0.4\n; FEATURE: Outer wall\nG1 X3 Y0 Z0.4 E0.5\n"
    private fun sliced(warnings: List<String> = emptyList()) {
        val model = GcodeParser.parse(gcode)
        val run = SliceRun(SliceOutcome(0, "Success."), 0, byteArrayOf(1, 2, 3), 10, emptyList(), null)
        scene.preview = model; scene.layerLow = 1; scene.layerHigh = model.layers.size; scene.mode = ViewMode.PREVIEW
        studio.state = SliceState.Done(run, model, warnings)
    }

    @Test fun thePreviewPanelShowsTheResultsAndHandsThePlateToPrinting() {
        cube(); sliced(); show()
        text("1h 41m").assertExists(); text("11.2 g").assertExists(); text("3.72 m").assertExists(); text("Layers").assertExists()
        text("Outer wall").assertExists(); text("Sparse infill").assertExists(); text("Travel").assertDoesNotExist()
        text("0.4").assertExists() // the layer rail shows the top layer's height
        text("Print").performClick()
        compose.runOnIdle {
            val p = assertNotNull(StudioSession.print)
            assertEquals("Mochi.gcode.3mf", p.name); assertEquals("Bambu Lab X1 Carbon 0.4 nozzle", p.printer)
            assertEquals(listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#00AE42")), p.filaments)
        }
        compose.onNodeWithContentDescription("Save").performClick()
        compose.runOnIdle { assertEquals(listOf("Mochi.gcode.3mf"), saved) }
        text("Saved to Downloads.").assertExists()
    }

    @Test fun warningsBlockPrintingAndTreeSupportsCarryANote() {
        cube(); studio.set("enable_support", Setting.One("1")); sliced(listOf("Nozzle temperature too high"))
        show()
        text("Nozzle temperature too high").assertExists()
        assertEquals(1, count("Tree supports: the part matches Bambu Studio"))
        text("Print").performClick()
        compose.runOnIdle { assertNull(StudioSession.print) }
    }

    @Test fun theSegmentedSwitchMovesBetweenPrepareAndPreview() {
        cube(); show()
        text("Preview").performClick()
        compose.runOnIdle { assertEquals(ViewMode.PREPARE, scene.mode) } // no slice yet: disabled
        sliced(); compose.waitForIdle()
        text("Prepare").performClick(); compose.runOnIdle { assertEquals(ViewMode.PREPARE, scene.mode) }
        text("Preview").performClick(); compose.runOnIdle { assertEquals(ViewMode.PREVIEW, scene.mode) }
    }

    @Test fun formattersAndColoursFollowTheirRules() {
        assertEquals("1h 41m", duration(6081)); assertEquals("2m 5s", duration(125))
        assertEquals("1.3", 1.26f.fmt()); assertEquals("3", 2.6f.fmt(0)); assertEquals("1.25", 1.254f.fmt(2)); assertEquals("1.25", 1.254f.fmt(9))
        assertEquals(hexColor("#FF7D38"), featureColor(io.github.gccammelli.pandy.studio.gcode.Feature.entries.first()))
        assertEquals(hexColor("#E0409C"), hexColor("zzz"))
        assertEquals(androidx.compose.ui.graphics.Color(0xFF00AE42), hexColor("#00AE42"))
    }

    /** Saves what the screen shows when PANDY_SHOTS names a folder (pictures for a pull request). */
    private fun shot(name: String) {
        val dir = System.getenv("PANDY_SHOTS") ?: return
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        java.io.File(dir, "$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun theLayersSheetSetsAdaptiveLayersRangesAndResets() {
        studio.addSample("Ball", io.github.gccammelli.pandy.studio.model.Shapes.lathe((0..40).map { i ->
            val t = Math.PI * i / 40; (if (i == 0 || i == 40) 0f else (10 * Math.sin(t)).toFloat()) to (10 - 10 * Math.cos(t)).toFloat() }, 48))
        val o = scene.objects.single()
        show()
        text("Uniform").performClick()
        text("Layer heights · Ball").assertExists()
        compose.onNodeWithTag("layers-summary").assertExists()
        compose.runOnIdle { assertEquals(100, studio.layerPlan()!!.objects[0].plan.count) } // 20 mm in 0.2 mm layers
        shot("layers-uniform")
        compose.onAllNodesWithText("Adaptive").onFirst().performClick()
        compose.runOnIdle { assertNotNull(o.layers.adaptive); assertTrue(studio.layerPlan()!!.objects[0].plan.count != 100) }
        text("Quality").assertExists(); text("Smoothing").assertExists()
        shot("layers-adaptive")
        compose.onNodeWithTag("layers-add-range").performScrollTo().performClick()
        compose.onNodeWithTag("range-from").performTextReplacement("2")
        compose.onNodeWithTag("range-to").performTextReplacement("5")
        compose.onNodeWithTag("range-height").performTextReplacement("0.4")
        text("Layers of 0.07–0.3 mm on this printer").assertExists() // the test printer: Bambu's defaults for a 0.4 nozzle
        compose.onNodeWithTag("range-height").performTextReplacement("0.1")
        compose.onNodeWithTag("range-add").performClick()
        compose.runOnIdle { assertEquals(listOf(io.github.gccammelli.pandy.studio.layers.HeightRange(2.0, 5.0, 0.1)), o.layers.ranges) }
        text("2–5 mm").performScrollTo().assertExists()
        shot("layers-range")
        compose.onNodeWithTag("layers-reset").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(o.layers.isUniform) }
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onAllNodesWithText("Uniform").onFirst().assertExists()
    }

    @Test fun theLayersSheetDrawsItsChartTunesAdaptiveLayersAndShowsImportedHeightsAndErrors() {
        studio.addSample("Ball", Shapes.box(20f, 20f, 20f)); studio.addSample("Disc", Shapes.box(20f, 20f, 4f))
        val (ball, disc) = scene.objects.toList()
        studio.setLayers(ball.id, io.github.gccammelli.pandy.studio.layers.LayerHeights(io.github.gccammelli.pandy.studio.layers.Adaptive(0.5, 2)))
        // A range the printer can't print: the disc's own error shows on its sheet, not on the ball's.
        studio.setLayers(disc.id, io.github.gccammelli.pandy.studio.layers.LayerHeights(ranges = listOf(io.github.gccammelli.pandy.studio.layers.HeightRange(1.0, 2.0, 0.5))))
        scene.selected = ball.id
        show()
        text("Adaptive").performClick()
        text("Layer heights · Ball").assertExists()
        val chart = compose.onNodeWithTag("layers-chart").captureToImage()
        assertTrue(chart.width > 0 && chart.height > 0)
        compose.onAllNodesWithTag("layers-error").assertCountEquals(0)
        text("Keep the finest layers").assertExists()
        // Every slider on screen: the sheet's quality and smoothing (and the object's scale behind it).
        val sliders = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        for (i in 0 until sliders.fetchSemanticsNodes().size) sliders[i].performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        compose.runOnIdle { val a = ball.layers.adaptive!!; assertTrue(a.quality != 0.5 || a.smoothing != 2, a.toString()) }
        text("Use these on every object of the plate").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(ball.layers, disc.layers) }
        compose.onNodeWithContentDescription("Close").performClick()
        // A profile from a file: the sheet says so and clears it.
        studio.setLayers(disc.id, io.github.gccammelli.pandy.studio.layers.LayerHeights(imported = listOf(0.0, 0.2, 2.0, 0.1, 4.0, 0.1)))
        studio.setLayers(ball.id, io.github.gccammelli.pandy.studio.layers.LayerHeights(ranges = listOf(io.github.gccammelli.pandy.studio.layers.HeightRange(1.0, 2.0, 0.5))))
        compose.runOnIdle { scene.selected = disc.id; scene.touch() }
        text("From file").performClick()
        text("The layer heights saved in the file.").assertExists()
        compose.onAllNodesWithTag("layers-error").assertCountEquals(0) // the ball's bad range is the ball's
        compose.onNodeWithTag("layers-chart").captureToImage()
        text("Clear").performClick()
        compose.runOnIdle { assertTrue(disc.layers.isUniform) }
        compose.onNodeWithContentDescription("Close").performClick()
        compose.runOnIdle { scene.selected = ball.id; scene.touch() }
        text("1 range").performClick()
        compose.onAllNodesWithTag("layers-error").assertCountEquals(1)
        compose.onNodeWithContentDescription("Remove range").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(ball.layers.isUniform) }
    }

    @Test fun theRangeEditorExplainsEveryMistakeAndTheQualityWords() {
        studio.addSample("Cube", Shapes.box(20f, 20f, 20f))
        val o = scene.objects.single()
        studio.setLayers(o.id, io.github.gccammelli.pandy.studio.layers.LayerHeights(ranges = listOf(io.github.gccammelli.pandy.studio.layers.HeightRange(1.0, 2.0, 0.1),
            io.github.gccammelli.pandy.studio.layers.HeightRange(3.0, 4.0, 0.1))))
        show()
        text("2 ranges").performClick()
        compose.onNodeWithTag("layers-add-range").performScrollTo().performClick()
        compose.onNodeWithTag("range-from").performTextReplacement("x"); text("Enter numbers").assertExists()
        compose.onNodeWithTag("range-from").performTextReplacement("5"); compose.onNodeWithTag("range-to").performTextReplacement("4")
        text("\"To\" must be above \"from\"").assertExists()
        compose.onNodeWithTag("range-from").performTextReplacement("25"); compose.onNodeWithTag("range-to").performTextReplacement("30")
        compose.onNodeWithTag("range-height").performTextReplacement("0.1")
        text("The object is 20 mm tall").assertExists()
        compose.onNodeWithTag("range-add").performClick() // refused: nothing added
        compose.runOnIdle { assertEquals(2, o.layers.ranges.size) }
        text("Cancel").performClick()
        compose.onNodeWithTag("layers-add-range").assertExists()
        text("Adaptive").performClick()
        compose.runOnIdle { studio.setLayers(o.id, o.layers.copy(adaptive = io.github.gccammelli.pandy.studio.layers.Adaptive(0.1))) }
        text("Faster").assertExists()
        compose.runOnIdle { studio.setLayers(o.id, o.layers.copy(adaptive = io.github.gccammelli.pandy.studio.layers.Adaptive(0.9))) }
        text("Finer").assertExists()
        compose.runOnIdle { studio.setLayers(o.id, o.layers.copy(adaptive = null)) }
        text("Every layer 0.2 mm, the process's height, apart from the ranges below.").assertExists()
    }
}
