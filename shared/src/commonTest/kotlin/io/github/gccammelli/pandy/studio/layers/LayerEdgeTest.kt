// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.layers

import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.LayerFiles
import io.github.gccammelli.pandy.studio.io.SceneObject
import io.github.gccammelli.pandy.studio.io.ThreeMf
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import io.github.gccammelli.pandy.studio.ui.StudioTestHost
import io.github.gccammelli.pandy.studio.ui.studioTestProfiles
import kotlinx.coroutines.runBlocking
import kotlin.test.*

/** The planner's, the 3MF files' and Studio's edges: bad input, empty plans, odd files and every refusal. */
class LayerEdgeTest {
    private val l = LayerShapes.x1c

    @Test fun settingsAndLimitsRefuseNonsense() {
        assertFailsWith<IllegalArgumentException> { Adaptive(quality = -0.1) }
        assertFailsWith<IllegalArgumentException> { Adaptive(smoothing = -1) }
        assertFailsWith<IllegalArgumentException> { LayerLimits(Double.NaN, 0.2, 0.08, 0.28) }
        assertFailsWith<IllegalArgumentException> { LayerLimits(0.2, 0.0, 0.08, 0.28) }
        assertFailsWith<IllegalArgumentException> { LayerLimits(0.2, 0.2, Double.NaN, 0.28) }
        assertFailsWith<IllegalArgumentException> { LayerLimits(0.2, 0.2, 0.08, Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { LayerLimits(0.2, 0.2, 0.0, 0.28) }
        assertTrue(LayerHeights(imported = listOf(0.0, 0.2, 1.0, 0.2)).let { !it.isUniform })
        assertTrue(LayerHeights(ranges = listOf(HeightRange(0.0, 1.0, 0.1))).let { !it.isUniform })
    }

    @Test fun limitsFillInWhatThePrinterLeavesOut() {
        val none = LayerLimits.of(emptyList(), emptyList(), emptyList(), 0.2, 0.2)
        assertEquals(LayerLimits(0.2, 0.2, 0.07, 0.3), none.copy(max = kotlin.math.round(none.max * 1000) / 1000))
        // Two nozzles, one value each list: the last value stands for the rest.
        val two = LayerLimits.of(listOf(0.4, 0.8), listOf(0.08), listOf(0.28), 0.2, 0.2)
        assertEquals(0.08, two.min); assertEquals(0.28, two.max)
        // A minimum above another nozzle's maximum: the range collapses to the minimum.
        val clash = LayerLimits.of(listOf(0.4, 0.2), listOf(0.2, 0.05), listOf(0.28, 0.1), 0.15, 0.15)
        assertEquals(clash.min, 0.15); assertTrue(clash.max >= clash.min)
    }

    @Test fun eachSheetShowsItsObjectsMessagesAndThePlates() {
        val names = listOf("Box", "Box2", "Ball")
        val all = listOf("Box: a", "Box2: b", "Ball is 3000 mm tall", "The prime tower needs: c")
        assertEquals(listOf("Box: a", "The prime tower needs: c"), LayerPlanner.forObject("Box", names, all))
        assertEquals(listOf("Ball is 3000 mm tall", "The prime tower needs: c"), LayerPlanner.forObject("Ball", names, all))
    }

    @Test fun anEmptyPlanIsHarmless() {
        val p = LayerPlan(DoubleArray(0))
        assertEquals(0.0, p.top); assertEquals(0.0, p.thinnest); assertEquals(0.0, p.thickest); assertEquals(0, p.count)
    }

    @Test fun targetsCopeWithOddMeshesAndRanges() {
        // Adaptive without a mesh: the process's height.
        val noMesh = LayerPlanner.target(LayerHeights(Adaptive()), 5.0, l)
        assertTrue(noMesh.values.all { it == 0.2 })
        // A range wholly above the object is ignored; a degenerate triangle and a tiny flat face change nothing.
        val above = LayerPlanner.target(LayerHeights(ranges = listOf(HeightRange(6.0, 8.0, 0.1))), 5.0, l)
        assertTrue(above.values.all { it == 0.2 }); assertTrue(above.features.isEmpty())
        val sliver = Mesh(floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 2f, 0f, 0f, 0f, 0f, 2f, 0.1f, 0f, 2f, 0f, 0.1f, 2f), intArrayOf(0, 1, 2, 3, 4, 5))
        val t = LayerPlanner.target(LayerHeights(Adaptive()), 2.0, l, sliver.positions, sliver.indices)
        assertTrue(t.features.isEmpty(), "a 0.005 mm² flat face is not a feature")
        // Smoothing over less than half a bin does nothing.
        val fine = LayerLimits(0.01, 0.005, 0.005, 0.02)
        val cone = LayerShapes.cone(5f, 2f)
        val raw = LayerPlanner.target(LayerHeights(Adaptive(1.0)), 2.0, fine, cone.positions, cone.indices).values
        val smooth = LayerPlanner.target(LayerHeights(Adaptive(1.0, smoothing = 1)), 2.0, fine, cone.positions, cone.indices).values
        assertContentEquals(raw, smooth)
    }

    @Test fun profilesAreReadAsTheEnginesReadThem() {
        val p = listOf(0.0, 0.2, 1.0, 0.1, 1.0, 0.3, 2.0, 0.2)
        assertEquals(0.2, LayerPlanner.profileAt(p, -1.0))
        assertEquals(0.15, LayerPlanner.profileAt(p, 0.5), 1e-12)
        assertEquals(0.3, LayerPlanner.profileAt(p, 1.0), 1e-12, "two points at one height: the later one")
        assertEquals(0.2, LayerPlanner.profileAt(p, 5.0), "flat past the last point")
        assertFailsWith<IllegalArgumentException> { LayerPlanner.profileAt(listOf(0.0, 0.2), 1.0) }
        // A sloped profile (Bambu Studio's own exports): the engine interpolates between points.
        val tops = LayerPlanner.engineTops(listOf(0.0, 0.2, 10.0, 0.1), 2.0, l)
        assertTrue(tops.zipWithNext().all { (a, b) -> b > a }); assertTrue(tops.last() >= 1.9)
        assertEquals("too few points", LayerPlanner.engineRejects(listOf(0.0, 0.2, 1.0), 1.0, l))
        assertEquals("too few points", LayerPlanner.engineRejects(listOf(0.0, 0.2, 0.5, 0.2, 1.0), 1.0, l))
        assertEquals("does not start at the bed", LayerPlanner.engineRejects(listOf(0.1, 0.2, 0.5, 0.2, 1.0, 0.2), 1.0, l))
        assertNull(LayerPlanner.parse(""))
        assertNull(LayerPlanner.parse("0;0.2"))
        assertNull(LayerPlanner.parse("0;0.2;1;0.2;2"))
    }

    @Test fun platesWithOneObjectOrOnlyTinyOnesShareNothing() {
        val ball = LayerShapes.input("ball", LayerShapes.sphere(10f), LayerHeights(Adaptive()))
        val alone = LayerPlanner.plate(listOf(ball), l, shared = true)
        assertFalse(alone.shared, "one object: no other stack to match"); assertNotNull(alone.objects[0].profile)
        val chips = listOf(LayerShapes.input("a", Shapes.box(5f, 5f, 0.1f), LayerHeights(Adaptive())), LayerShapes.input("b", Shapes.box(5f, 5f, 0.15f), LayerHeights.UNIFORM))
        val tiny = LayerPlanner.plate(chips, l, shared = true)
        assertTrue(tiny.objects.all { it.profile == null }, "one layer each: the engine's own")
        val huge = LayerInput("tower", 3000.0, LayerPlanner.target(LayerHeights(Adaptive()), 3000.0, l), true)
        val refused = LayerPlanner.plate(listOf(huge, ball), l, shared = false)
        assertTrue(refused.objects.all { it.profile == null && it.plan.count == 1 })
    }

    @Test fun problemsNameEveryBadRangeAndUnreadableProfile() {
        assertTrue(LayerPlanner.problems("o", LayerHeights(ranges = listOf(HeightRange(Double.NaN, 1.0, 0.1))), 5.0, l).single().contains("empty"))
        assertTrue(LayerPlanner.problems("o", LayerHeights(imported = listOf(0.0, 0.2, 1.0)), 5.0, l).single().contains("can't be read"))
        assertTrue(LayerPlanner.problems("o", LayerHeights(Adaptive()), Double.NaN, l).single().contains("taller than any printer"))
    }

    @Test fun layerFilesSkipWhatTheyCantUse() {
        val cube = SceneObject("cube", Shapes.box(5f, 5f, 5f), Mat4.identity(), LayerHeights(imported = listOf(0.0, 0.2, 2.0, 0.1, 5.0, 0.1)))
        // A profile for an object that isn't there is not written; imported settings round-trip.
        val bytes = ThreeMf.writePlain(listOf(cube), null, listOf(null, listOf(0.0, 0.2, 1.0, 0.2, 5.0, 0.2)))
        assertNull(Zip.read(bytes)[LayerFiles.PROFILE])
        assertEquals(cube.layers, ThreeMf.read(bytes).single().layers)
        val base = Zip.read(ThreeMf.writePlain(listOf(SceneObject("cube", Shapes.box(5f, 5f, 5f), Mat4.identity()))))
        fun read(vararg files: Pair<String, String>) = ThreeMf.read(Zip.write(base.toList() + files.map { it.first to it.second.encodeToByteArray() })).single().layers
        assertEquals(LayerHeights.UNIFORM, read(LayerFiles.PANDY to """{"objects":{"id":1}}"""))
        assertEquals(LayerHeights.UNIFORM, read(LayerFiles.PANDY to """{"objects":[3,"x",{"id":"one"}]}"""))
        assertEquals(LayerHeights(Adaptive()), read(LayerFiles.PANDY to """{"objects":[{"id":1,"adaptive":{"quality":"x","smoothing":"y","keep_min":"z"}}]}"""))
        assertEquals(LayerHeights.UNIFORM, read(LayerFiles.PANDY to """{"objects":[{"id":1,"imported":[0,"x",1,0.2]}]}"""))
        assertEquals(LayerHeights.UNIFORM, read(LayerFiles.PANDY to """{"objects":[{"id":1,"uniform":true}]}"""))
        assertEquals(LayerHeights(Adaptive(0.5, 0, true)), read(LayerFiles.PANDY to """{"objects":[{"id":1,"adaptive":{"quality":{},"keep_min":true},"ranges":[5,{"from":1}],"imported":[0,0.2,1,0.2]}]}"""))
        assertEquals(LayerHeights.UNIFORM, read(LayerFiles.PANDY to """{"objects":[{"id":1,"imported":{"a":1}}]}"""))
        // A NaN quality falls back to the default instead of failing the whole file.
        assertEquals(LayerHeights(Adaptive(0.5), listOf(HeightRange(1.0, 2.0, 0.1))),
            read(LayerFiles.PANDY to """{"objects":[{"id":1,"adaptive":{"quality":"NaN","smoothing":"Infinity"},"ranges":[{"from":"NaN","to":1,"height":0.1},{"from":1,"to":2,"height":0.1}]}]}"""))
        // Ranges: ids that aren't numbers, missing bounds, empty or zero heights and objects with nothing usable.
        val xml = """<objects><object id="x"><range min_z="0" max_z="1"><option opt_key="layer_height">0.1</option></range></object>
            <object id="1"><range max_z="1"><option opt_key="layer_height">0.1</option></range><range min_z="2" max_z="1"><option opt_key="layer_height">0.1</option></range>
            <range min_z="0" max_z="1"><option opt_key="layer_height">0</option></range></object></objects>"""
        assertEquals(LayerHeights.UNIFORM, read(LayerFiles.RANGES to xml))
        // A range and a profile for the same object: both kept, the profile as imported.
        val both = read(LayerFiles.RANGES to """<objects><object id="1"><range min_z="1" max_z="2"><option opt_key="layer_height">0.1</option></range></object></objects>""",
            LayerFiles.PROFILE to "object_id=1|0;0.2;1;0.2;5;0.2\nobject_id=1|0;0.2;1;0.1;5;0.1;6")
        assertEquals(LayerHeights(ranges = listOf(HeightRange(1.0, 2.0, 0.1)), imported = listOf(0.0, 0.2, 1.0, 0.2, 5.0, 0.2)), both)
        assertEquals(LayerHeights.UNIFORM, read(LayerFiles.PROFILE to "object_id=1|0;0.2;1;20;5;0.2"), "a 20 mm layer is no profile")
    }

    private val profiles = studioTestProfiles.toMutableMap().also {
        it["profiles/BBL/process/std.json"] = it.getValue("profiles/BBL/process/std.json").replace("\"layer_height\":\"0.2\"",
            "\"layer_height\":\"0.2\",\"enable_prime_tower\":\"1\",\"timelapse_type\":\"1\"")
    }

    @Test fun sharedStacksRefuseIndependentSupportsAndPreciseZ() = runBlocking {
        val s = Studio(StudioTestHost(profiles), this); s.load().join()
        s.addSample("ball", Shapes.box(10f, 10f, 10f)); s.addSample("cube", Shapes.box(10f, 10f, 10.03f))
        s.setLayers(s.scene.objects[0].id, LayerHeights(Adaptive()))
        assertTrue(s.layerPlan()!!.shared)
        s.set("independent_support_layer_height", Setting.One("1"))
        assertTrue(s.layerPlan()!!.errors.isEmpty(), "independent support heights without supports don't matter")
        s.set("enable_support", Setting.One("1"))
        assertTrue(s.layerPlan()!!.errors.any { "independent support layer height" in it })
        s.set("independent_support_layer_height", Setting.One("0"))
        s.set("precise_z_height", Setting.One("1"))
        val plan = s.layerPlan()!!
        assertTrue(plan.objects.any { kotlin.math.abs(it.plan.top - it.height) > 1e-4 }, "10 and 10.03 mm can't both get a boundary")
        assertTrue(plan.errors.any { "Precise Z height" in it })
        s.scene.objects[1].scale = io.github.gccammelli.pandy.studio.model.Vec3(1f, 1f, 1.5f); s.invalidate()
        assertTrue(s.layerPlan()!!.errors.none { "Precise Z height" in it }, "15 mm: every top on a boundary")
        s.set("precise_z_height", Setting.One("0"))
        s.set("timelapse_type", Setting.One("0")); s.set("enable_wrapping_detection", Setting.One("1")); assertTrue(s.primeTower(), "wrapping detection needs the tower")
        s.set("enable_wrapping_detection", Setting.One("0")); assertFalse(s.primeTower())
        s.set("spiral_mode", Setting.One("1")); assertFalse(s.primeTower(), "a vase has no tower")
        s.set("spiral_mode", Setting.One("0")); s.set("enable_prime_tower", Setting.One("0")); assertFalse(s.primeTower())
    }

    @Test fun orcaShrinkageAndRaftsAreChecked() = runBlocking {
        val files = studioTestProfiles.toMutableMap()
        files["profiles/BBL/filament/pla.json"] = files.getValue("profiles/BBL/filament/pla.json").replace("\"filament_type\":[\"PLA\"]",
            "\"filament_type\":[\"PLA\"],\"filament_shrinkage_compensation_z\":[\"99.5%\"]")
        val orca = object : Platform by StudioTestHost(files) { override suspend fun engineInfo() = io.github.gccammelli.pandy.studio.slicer.EngineInfo("2.5.0", "e", "r", id = "orca", name = "OrcaSlicer") }
        val s = Studio(orca, this); s.load().join()
        s.addSample("ball", LayerShapes.sphere(10f)); s.setLayers(s.scene.objects[0].id, LayerHeights(Adaptive()))
        assertTrue(s.layerPlan()!!.errors.any { "shrinkage" in it }, s.layerPlan()!!.errors.toString())
        s.setLayers(s.scene.objects[0].id, LayerHeights.UNIFORM); assertTrue(s.layerPlan()!!.errors.isEmpty(), "uniform layers don't mind shrinkage")
        s.setLayers(s.scene.objects[0].id, LayerHeights(Adaptive()))
        // A raft is support too, for the organic check and for a support filament's tower.
        s.set("raft_layers", Setting.One("2")); s.set("support_type", Setting.One("tree(auto)"))
        assertTrue(s.layerPlan()!!.errors.any { "organic" in it })
        // Setting and sharing an unknown object changes nothing.
        s.setLayers(999L, LayerHeights.UNIFORM); s.shareLayers(999L)
        val same = s.scene.objects[0].layers; s.setLayers(s.scene.objects[0].id, same)
        assertEquals(LayerHeights(Adaptive()), s.scene.objects[0].layers)
    }

    @Test fun aSliceStoppedByLayerErrorsSaysAllOfThemOnce() = runBlocking {
        val s = Studio(StudioTestHost(), this); s.load().join()
        s.addSample("a", Shapes.box(5f, 5f, 5f)); s.addSample("b", Shapes.box(5f, 5f, 5f))
        s.scene.objects.forEach { s.setLayers(it.id, LayerHeights(ranges = listOf(HeightRange(1.0, 2.0, 0.9)))) }
        s.slice()
        val msg = (s.state as SliceState.Failed).message
        assertEquals(2, msg.lines().size, msg)
        assertNull(Studio.plainReason("[2026] log line"))
        assertNull(Studio.plainReason("short"))
        assertNull(Studio.plainReason("lowercase sentence that is long enough"))
        assertNull(Studio.plainReason("A" + "a".repeat(500)))
        val first = io.github.gccammelli.pandy.studio.slicer.SliceRun(io.github.gccammelli.pandy.studio.slicer.SliceOutcome(-51, "Refused."), 1, null, 1, listOf("run found error, return -51, exit..."), null)
        assertEquals("Refused.", Studio.failureReason(first))
    }
}

class LayerStudioEdgeTest {
    private fun host(files: Map<String, String> = studioTestProfiles, log: List<String> = emptyList(), fail: String? = null) = object : Platform by StudioTestHost(files) {
        override suspend fun slice(job: io.github.gccammelli.pandy.studio.slicer.SliceJob, onLog: (String) -> Unit): io.github.gccammelli.pandy.studio.slicer.SliceRun {
            log.forEach(onLog)
            if (fail != null) throw IllegalStateException(fail)
            val gcode = "G28\nG29\n; CHANGE_LAYER\n; Z_HEIGHT: 0.2\n; LAYER_HEIGHT: 0.2\n; FEATURE: Outer wall\nG1 X1 Y0 Z0.2 E0.5\n"
            return io.github.gccammelli.pandy.studio.slicer.SliceRun(io.github.gccammelli.pandy.studio.slicer.SliceOutcome(0, "Success."), 0,
                Zip.write(listOf("Metadata/plate_1.gcode" to gcode.encodeToByteArray())), 1, emptyList(), null)
        }
    }

    @Test fun limitsReadOddPresetValues() = runBlocking {
        val files = studioTestProfiles.toMutableMap()
        files["profiles/BBL/machine/x1c.json"] = files.getValue("profiles/BBL/machine/x1c.json").replace("\"printable_height\":\"250\"",
            "\"printable_height\":\"250\",\"min_layer_height\":\"0.1\",\"max_layer_height\":\"0.25\"")
        val s = Studio(host(files), this); s.load().join()
        assertEquals(0.1, s.layerLimits()!!.min); assertEquals(0.25, s.layerLimits()!!.max)
        s.set("initial_layer_print_height", Setting.One("0")); assertEquals(0.2, s.layerLimits()!!.first, "a zero first layer: the layer height")
        s.set("initial_layer_print_height", Setting.One("0.3")); s.set("layer_height", Setting.One("0.12")); s.set("raft_layers", Setting.One("2"))
        assertEquals(0.12, s.layerLimits()!!.first, "over a raft the object starts with a normal layer, as both engines do")
        s.set("raft_layers", Setting.One("0")); assertEquals(0.3, s.layerLimits()!!.first)
        s.set("layer_height", Setting.One("0")); assertNull(s.layerLimits())
        s.addSample("cube", Shapes.box(5f, 5f, 5f))
        assertNull(s.layerPlan(), "uniform objects without limits: nothing to plan")
        assertNotNull(s.job(null), "a job without a layer plan is the engine's own layers")
        assertNull(Zip.read(s.job(null)!!.model3mf)[LayerFiles.PROFILE])
        s.slice(); while (s.state is SliceState.Running) kotlinx.coroutines.yield()
        assertTrue(s.state is SliceState.Done, s.state.toString())
        // With a raft the G-code's layers sit higher: the check against the plan stands aside.
        s.set("layer_height", Setting.One("0.2")); s.set("raft_layers", Setting.One("2"))
        s.setLayers(s.scene.objects[0].id, LayerHeights(ranges = listOf(HeightRange(1.0, 2.0, 0.1))))
        s.slice(); while (s.state is SliceState.Running) kotlinx.coroutines.yield()
        assertTrue((s.state as SliceState.Done).warnings.none { it.startsWith("cube:") }, (s.state as SliceState.Done).warnings.toString())
    }

    @Test fun beforePresetsLoadThereIsNoPlan() = runBlocking {
        val s = Studio(host(), this)
        s.addSample("cube", Shapes.box(5f, 5f, 5f)); s.setLayers(s.scene.objects[0].id, LayerHeights(Adaptive()))
        assertNull(s.layerLimits()); assertNull(s.layerPlan()); assertFalse(s.primeTower())
    }

    @Test fun anEmptyMeshHasNoHeight() = runBlocking {
        val s = Studio(host(), this); s.load().join()
        s.addSample("nothing", Mesh.empty); s.setLayers(s.scene.objects[0].id, LayerHeights(Adaptive()))
        val plan = s.layerPlan()!!
        assertEquals(0.0, plan.objects[0].height); assertNull(plan.objects[0].profile)
    }

    @Test fun anEngineRefusalStreamedLikeOrcasIsShown() = runBlocking {
        val s = Studio(host(log = listOf("[info] slicing", "Some objects are too close to each other.", "run found error, return -51, exit..."), fail = "There are some incorrect slicing parameters in the 3mf."), this)
        s.load().join(); s.addSample("cube", Shapes.box(5f, 5f, 5f))
        s.slice(); while (s.state is SliceState.Running) kotlinx.coroutines.yield()
        assertEquals("Some objects are too close to each other.", (s.state as SliceState.Failed).message)
        val bare = io.github.gccammelli.pandy.studio.slicer.SliceRun(null, 2, null, 1, listOf("run found error, return -51, exit..."), null)
        assertTrue(Studio.failureReason(bare).startsWith("The slicer stopped (code 2)."))
    }
}
