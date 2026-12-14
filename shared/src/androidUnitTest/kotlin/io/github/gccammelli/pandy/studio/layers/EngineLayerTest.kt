// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.layers

import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.ThreeMf
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.EngineInfo
import io.github.gccammelli.pandy.studio.slicer.ProfileSource
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.slicer.SliceOutcome
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.*

/**
 * Variable layer heights through the real slicer: Bambu Studio's command line (the same 02.08.02.61 source the plugin
 * builds), run on this computer. Set PANDY_BAMBU_CLI to its AppRun and PANDY_BAMBU_RESOURCES to its resources folder:
 *
 *     PANDY_BAMBU_CLI=~/bs-test/bambu-studio/AppRun PANDY_BAMBU_RESOURCES=~/bs-test/bambu-studio/resources \
 *       ./gradlew :shared:testDebugUnitTest --tests '*EngineLayerTest*'
 *
 * Skipped without them. Each case slices a plate and reads the G-code back: every planned layer is printed at its
 * height, no layer is outside the printer's limits, Z only goes up within an object, and the engine's own safety
 * refusals (prime tower with mismatched layers) are what the app's checks predict.
 */
class EngineLayerTest {
    private val cli = System.getenv("PANDY_BAMBU_CLI")?.let(::File)
    private val resources = System.getenv("PANDY_BAMBU_RESOURCES")?.let(::File)

    private inner class Desktop : Platform {
        val settings = mutableMapOf<String, String>()
        var lastModel: ByteArray? = null
        override suspend fun pickModels() = emptyList<Pair<String, ByteArray>>()
        override suspend fun engineInfo() = EngineInfo("02.08.02.61", "desktop", "desktop")
        override fun loadSetting(key: String) = settings[key]
        override fun saveSetting(key: String, value: String) { settings[key] = value }
        override suspend fun profiles() = ProfileSource { File(resources!!, it).takeIf { f -> f.isFile }?.readText() }
        override suspend fun slice(job: SliceJob, onLog: (String) -> Unit): SliceRun = run(job)
        lateinit var studio: Studio
        fun run(job: SliceJob): SliceRun {
            lastModel = job.model3mf
            val dir = kotlin.io.path.createTempDirectory("pandy-layers").toFile()
            for ((name, bytes) in job.resolvedFiles(studio.library!!)) File(dir, name).writeBytes(bytes)
            val started = System.currentTimeMillis()
            val p = ProcessBuilder(listOf(cli!!.path) + job.arguments() + listOf("--outputdir", dir.path)).directory(dir).redirectErrorStream(true)
                .redirectOutput(File(dir, "log.txt")).start()
            assertTrue(p.waitFor(10, TimeUnit.MINUTES), "the slicer finished")
            val out = File(dir, SliceJob.OUTPUT).takeIf { it.isFile }?.readBytes()
            val outcome = SliceOutcome.parse(File(dir, "result.json").takeIf { it.isFile }?.readText())
            return SliceRun(outcome, p.exitValue(), out, System.currentTimeMillis() - started, File(dir, "log.txt").readLines().takeLast(40), dir)
        }
    }

    /** A layer change in the G-code: its print Z and the thickness the slicer wrote for it. */
    data class GLayer(val z: Double, val height: Double)

    private fun layers(gcode: String): List<GLayer> {
        val out = ArrayList<GLayer>(); var z: Double? = null
        for (line in gcode.lineSequence()) {
            val t = line.trim()
            when {
                t == "; CHANGE_LAYER" -> z = null
                t.startsWith("; Z_HEIGHT:") -> z = t.substringAfter(':').trim().toDouble()
                // The first LAYER_HEIGHT after a layer change is the layer's; bridges write their own thicker ones later.
                t.startsWith("; LAYER_HEIGHT:") && z != null -> { out += GLayer(z!!, t.substringAfter(':').trim().toDouble()); z = null }
            }
        }
        return out
    }

    private fun gcode(run: SliceRun) = Zip.read(run.sliced!!).getValue("Metadata/plate_1.gcode").decodeToString()

    private fun studio(printer: String = "Bambu Lab X1 Carbon 0.4 nozzle", process: String = "0.20mm Standard @BBL X1C"): Pair<Studio, Desktop> = runBlocking {
        assumeTrue("PANDY_BAMBU_CLI and PANDY_BAMBU_RESOURCES point at a Bambu Studio build", cli?.canExecute() == true && resources?.isDirectory == true)
        val host = Desktop()
        val s = Studio(host, scope); host.studio = s
        s.load(printer).join()
        assertNull(s.loadError, s.loadError)
        s.processes.firstOrNull { it.name == process }?.let(s::chooseProcess)
        s to host
    }

    /** Studio runs its work on one thread of its own, as on the phone's main thread. */
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() +
        java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher())

    private fun Studio.sliceNow(): SliceState {
        runBlocking(scope.coroutineContext) { slice() }
        val deadline = System.currentTimeMillis() + 15 * 60_000
        while (state is SliceState.Running && System.currentTimeMillis() < deadline) Thread.sleep(100)
        return state
    }

    private val places = HashMap<Studio, MutableList<Pair<Float, Float>>>()

    /** Adds an object at (x, y): every object keeps its own place (adding several arranges the plate). */
    private fun Studio.add(name: String, mesh: Mesh, layers: LayerHeights, x: Float, y: Float) {
        addSample(name, mesh); setLayers(scene.objects.last().id, layers)
        val at = places.getOrPut(this) { mutableListOf() }.also { it += x to y }
        scene.objects.forEachIndexed { i, o -> o.x = at[i].first; o.y = at[i].second }
        scene.touch(); invalidate()
    }

    /**
     * Every planned layer is in the G-code. [oneStack]: the G-code's layers are one object's (or one shared) stack, so
     * each LAYER_HEIGHT is a real layer and must be within the limits; merged stacks (several objects by layer) write
     * the step between neighbouring objects' layers instead.
     */
    private fun assertPrinted(plan: PlateLayers, g: List<GLayer>, limits: LayerLimits, oneStack: Boolean = true) {
        val zs = g.map { it.z }.sorted()
        for (o in plan.objects) for ((i, top) in o.plan.tops.withIndex())
            assertTrue(zs.any { abs(it - top) <= LayerPlanner.GCODE_Z }, "${o.name}: layer $i at $top is printed (have ${zs.filter { abs(it - top) < 0.3 }})")
        if (oneStack) for (l in g.drop(1)) assertTrue(l.height <= limits.max + 1e-3 && l.height >= limits.min - 1e-3, "layer at ${l.z} is ${l.height} mm, outside ${limits.min}–${limits.max}")
        assertTrue(LayerPlanner.verify(g.map { it.z }, plan, raft = false).isEmpty(), "the app's own check agrees")
    }

    /** Two lists of heights, equal within the G-code's rounding. */
    private fun assertSameZ(expected: List<Double>, actual: List<Double>, what: String) {
        assertEquals(expected.size, actual.size, "$what: layer count")
        for (i in expected.indices) assertEquals(expected[i], actual[i], LayerPlanner.GCODE_Z, "$what: layer $i")
    }

    @Test fun anAdaptiveSphereIsPrintedOnItsPlannedLayers() {
        val (s, _) = studio()
        s.add("ball", LayerShapes.sphere(12f), LayerHeights(Adaptive(1.0)), 128f, 128f)
        val plan = s.layerPlan()!!; assertTrue(plan.errors.isEmpty(), plan.errors.toString())
        val done = s.sliceNow() as? SliceState.Done ?: fail("slice: ${s.state}")
        assertTrue(done.warnings.isEmpty(), done.warnings.toString())
        val g = layers(gcode(done.run))
        val limits = s.layerLimits()!!
        assertPrinted(plan, g, limits)
        assertEquals(plan.objects[0].plan.count, g.size, "one G-code layer per planned layer")
        assertEquals(24.0, g.last().z, 2e-3, "the last layer ends on the top")
        assertTrue(g.zipWithNext().all { (a, b) -> b.z > a.z }, "Z only goes up")
        assertTrue(g.map { it.height }.toSet().size > 5, "the layers really vary")
        for ((a, b) in g.zipWithNext()) assertEquals(b.z - a.z, b.height, 2e-3, "each layer's thickness is the step from the one below: no gap, no overlap")
    }

    @Test fun differentObjectsByLayerMergeIntoOneRisingZ() {
        val (s, _) = studio()
        s.add("ball", LayerShapes.sphere(10f), LayerHeights(Adaptive(1.0)), 90f, 128f)
        s.add("cube", Shapes.box(20f, 20f, 15f), LayerHeights(ranges = listOf(HeightRange(3.0, 7.0, 0.1))), 160f, 128f)
        s.add("plain", Shapes.box(10f, 10f, 8f), LayerHeights.UNIFORM, 128f, 180f)
        assertFalse(s.primeTower(), "one filament: no prime tower")
        val plan = s.layerPlan()!!; assertTrue(plan.errors.isEmpty(), plan.errors.toString()); assertFalse(plan.shared)
        val done = s.sliceNow() as? SliceState.Done ?: fail("slice: ${s.state}")
        assertTrue(done.warnings.isEmpty(), done.warnings.toString())
        val g = layers(gcode(done.run))
        assertPrinted(plan, g, s.layerLimits()!!, oneStack = false)
        // By layer: one Z order for the whole plate, never down, so the nozzle never drags through a printed layer.
        assertTrue(g.zipWithNext().all { (a, b) -> b.z >= a.z - 1e-9 }, g.map { it.z }.zipWithNext().firstOrNull { (a, b) -> b < a }.toString())
        val allTops = plan.objects.flatMap { it.plan.tops.toList() }.map { Math.round(it * 1000) }.toSet()
        assertEquals(allTops.size, g.map { Math.round(it.z * 1000) }.toSet().size, "every G-code layer is some object's layer")
    }

    @Test fun byObjectEachObjectPrintsItsOwnStack() {
        val (s, _) = studio()
        s.set("print_sequence", Setting.One("by object"))
        s.add("ball", LayerShapes.sphere(8f), LayerHeights(Adaptive(1.0)), 70f, 128f)
        s.add("cube", Shapes.box(15f, 15f, 12f), LayerHeights(ranges = listOf(HeightRange(2.0, 5.0, 0.12))), 170f, 128f)
        val plan = s.layerPlan()!!; assertTrue(plan.errors.isEmpty(), plan.errors.toString())
        val done = s.sliceNow() as? SliceState.Done ?: fail("slice: ${s.state}")
        val g = layers(gcode(done.run))
        // Two runs of rising Z: one object, then the other from the bed again.
        val restarts = g.zipWithNext().count { (a, b) -> b.z < a.z - 1e-9 }
        assertEquals(1, restarts, "two objects, one after the other")
        val split = g.zipWithNext().indexOfFirst { (a, b) -> b.z < a.z - 1e-9 } + 1
        val blocks = listOf(g.subList(0, split), g.subList(split, g.size))
        for (o in plan.objects) {
            val block = blocks.firstOrNull { b -> b.size == o.plan.count && abs(b.last().z - o.plan.top) < 2e-3 } ?: fail("${o.name}: no block of ${o.plan.count} layers")
            assertSameZ(o.plan.tops.toList(), block.map { it.z }, o.name)
            for (l in block.drop(1)) assertTrue(s.layerLimits()!!.allows(l.height) || abs(l.height - s.layerLimits()!!.max) < 1e-3, "${o.name}: ${l.height} at ${l.z}")
        }
        assertPrinted(plan, g, s.layerLimits()!!, oneStack = false)
    }

    @Test fun withAPrimeTowerTheObjectsShareOneStackAndTheEngineAcceptsIt() {
        val (s, _) = studio()
        s.set("timelapse_type", Setting.One("1"))
        assertTrue(s.primeTower(), "a smooth timelapse: the engine builds a prime tower")
        s.add("ball", LayerShapes.sphere(10f), LayerHeights(Adaptive(1.0)), 90f, 128f)
        s.add("cube", Shapes.box(20f, 20f, 13.3f), LayerHeights(ranges = listOf(HeightRange(3.0, 7.0, 0.1))), 160f, 128f)
        val plan = s.layerPlan()!!; assertTrue(plan.errors.isEmpty(), plan.errors.toString()); assertTrue(plan.shared)
        val done = s.sliceNow() as? SliceState.Done ?: fail("slice: ${s.state}")
        val g = layers(gcode(done.run))
        assertPrinted(plan, g, s.layerLimits()!!)
        assertTrue(g.zipWithNext().all { (a, b) -> b.z > a.z }, "one shared, rising stack")
        assertTrue(gcode(done.run).contains("; FEATURE: Prime tower"), "the tower is there")
        assertSameZ(plan.objects.maxBy { it.plan.count }.plan.tops.toList(), g.map { it.z }, "the shared stack")
    }

    @Test fun twoFilamentsOnOneObjectBuildNoTowerSoLayersNeedNotMatch() {
        val (s, host) = studio()
        s.setFilament(1, s.filamentChoices.first { it.name.startsWith("Bambu PLA Basic") })
        s.add("ball", LayerShapes.sphere(10f), LayerHeights(Adaptive(1.0)), 90f, 128f)
        s.add("cube", Shapes.box(20f, 20f, 13.3f), LayerHeights.UNIFORM, 160f, 128f)
        assertFalse(s.primeTower(), "every object prints with filament 1: the engine leaves out the tower")
        val plan = s.layerPlan()!!; assertFalse(plan.shared)
        val done = s.sliceNow() as? SliceState.Done ?: fail("slice: ${s.state}")
        assertFalse(gcode(done.run).contains("; FEATURE: Prime tower"), "no tower")
        assertPrinted(plan, layers(gcode(done.run)), s.layerLimits()!!, oneStack = false)
    }

    @Test fun theEngineRefusesMismatchedLayersUnderAPrimeTowerAsTheAppPredicts() {
        val (s, host) = studio()
        s.set("timelapse_type", Setting.One("1")) // a smooth timelapse always has a prime tower, even with one filament
        s.add("ball", LayerShapes.sphere(10f), LayerHeights(Adaptive(1.0)), 90f, 128f)
        s.add("cube", Shapes.box(20f, 20f, 13.3f), LayerHeights.UNIFORM, 160f, 128f)
        // What the app would send without sharing: each object its own stack.
        val separate = s.layerPlan(s.scene.objects.toList())!!.let { shared ->
            val limits = s.layerLimits()!!
            val ball = s.scene.objects[0]
            val mesh = ball.mesh.transformed(ball.transform())
            val h = shared.objects[0].height
            val own = LayerPlanner.plan(LayerPlanner.target(ball.layers, h, limits, mesh.positions, mesh.indices), h, limits)
            listOf(LayerPlanner.profile(own, own.count, h), null)
        }
        val job = s.job()!!.copy(model3mf = ThreeMf.writePlain(s.scene.sceneObjects(), "Textured PEI Plate", separate))
        val run = host.run(job)
        assertFalse(run.ok, "the engine must refuse")
        assertEquals("The prime tower is only supported if all objects have the same variable layer height", Studio.failureReason(run))
    }

    @Test fun bambuStudioSilentlyDropsAProfileBeyondTheNozzleAndTheAppNotices() {
        val (s, host) = studio()
        s.add("ball", LayerShapes.sphere(10f), LayerHeights(Adaptive(1.0)), 128f, 128f)
        val plan = s.layerPlan()!!
        val good = plan.objects[0].profile!!
        val tooThin = good.mapIndexed { i, v -> if (i % 2 == 1 && i > 1) minOf(v, 0.05) else v } // under the 0.08 mm minimum
        assertEquals("has a layer beyond the printer's limits", LayerPlanner.engineRejects(tooThin, plan.objects[0].height, s.layerLimits()!!))
        val run = host.run(s.job()!!.copy(model3mf = ThreeMf.writePlain(s.scene.sceneObjects(), "Textured PEI Plate", listOf(tooThin))))
        assertTrue(run.ok, "Bambu Studio slices anyway")
        val g = layers(gcode(run))
        assertTrue(g.drop(1).all { abs(it.height - 0.2) < 1e-3 }, "with uniform layers: it dropped the profile without a word")
        assertTrue(LayerPlanner.verify(g.map { it.z }, plan, raft = false).isNotEmpty(), "the app's G-code check sees it")
    }

    @Test fun organicTreeSupportsAreRefusedBeforeSlicing() {
        val (s, _) = studio()
        s.add("ball", LayerShapes.sphere(10f), LayerHeights(Adaptive(1.0)), 128f, 128f)
        s.set("enable_support", Setting.One("1")); s.set("support_type", Setting.One("tree(auto)")); s.set("support_style", Setting.One("tree_organic"))
        val state = s.sliceNow()
        assertTrue(state is SliceState.Failed && state.message.contains("organic"), state.toString())
    }
}
