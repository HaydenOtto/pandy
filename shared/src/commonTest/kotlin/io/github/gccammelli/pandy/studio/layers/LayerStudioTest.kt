// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.layers

import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.LayerFiles
import io.github.gccammelli.pandy.studio.io.SceneObject
import io.github.gccammelli.pandy.studio.io.ThreeMf
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.model.Vec3
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.slicer.SliceOutcome
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import io.github.gccammelli.pandy.studio.ui.StudioTestHost
import io.github.gccammelli.pandy.studio.ui.studioTestProfiles
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.math.abs
import kotlin.test.*

/** Layer heights through Studio: the job, the checks before slicing, the 3MF it writes and reads back. */
class LayerStudioTest {
    /** The test printer with Bambu's X1C limits (0.08–0.28 mm) and a 0.2 mm first layer. */
    private val profiles = studioTestProfiles.toMutableMap().also {
        it["profiles/BBL/machine/x1c.json"] = it.getValue("profiles/BBL/machine/x1c.json").replace("\"printable_height\":\"250\"",
            "\"printable_height\":\"250\",\"min_layer_height\":[\"0.08\"],\"max_layer_height\":[\"0.28\"]")
        it["profiles/BBL/process/std.json"] = it.getValue("profiles/BBL/process/std.json").replace("\"layer_height\":\"0.2\"",
            "\"layer_height\":\"0.2\",\"initial_layer_print_height\":\"0.2\",\"enable_prime_tower\":\"1\"")
    }
    private val jobs = mutableListOf<SliceJob>()
    private fun host() = object : Platform by StudioTestHost(profiles) {
        override suspend fun slice(job: SliceJob, onLog: (String) -> Unit): SliceRun {
            jobs += job
            val gcode = "G28\nG29\n; CHANGE_LAYER\n; Z_HEIGHT: 0.2\n; LAYER_HEIGHT: 0.2\n; FEATURE: Outer wall\nG1 X1 Y0 Z0.2 E0.5\n"
            return SliceRun(SliceOutcome(0, "Success."), 0, Zip.write(listOf("Metadata/plate_1.gcode" to gcode.encodeToByteArray())), 1, emptyList(), null)
        }
    }

    private fun profileFile(job: SliceJob) = Zip.read(job.model3mf)[LayerFiles.PROFILE]?.decodeToString()

    @Test fun limitsComeFromThePrinterAndProcess() = runBlocking {
        val s = Studio(host(), this); s.load().join()
        assertEquals(LayerLimits(0.2, 0.2, 0.08, 0.28), s.layerLimits())
        s.set("initial_layer_print_height", Setting.One("0.24"))
        assertEquals(0.24, s.layerLimits()!!.first)
        s.set("layer_height", Setting.One("0.12"))
        assertEquals(0.12, s.layerLimits()!!.layer)
    }

    @Test fun aUniformPlateSendsNoProfile() = runBlocking {
        val s = Studio(host(), this); s.load().join()
        s.addSample("cube", Shapes.box(10f, 10f, 10f))
        assertNull(profileFile(s.job()!!))
        assertNull(Zip.read(s.job()!!.model3mf)[LayerFiles.PANDY])
    }

    @Test fun anAdaptiveObjectSendsAProfileTheEngineKeeps() = runBlocking {
        val s = Studio(host(), this); s.load().join()
        s.addSample("ball", LayerShapes.sphere(10f))
        val o = s.scene.objects.single()
        s.setLayers(o.id, LayerHeights(Adaptive(0.8)))
        val plan = s.layerPlan()!!
        assertTrue(plan.errors.isEmpty(), plan.errors.toString())
        val text = profileFile(s.job()!!)!!
        assertTrue(text.startsWith("object_id=1|0.0;0.2;"), text.take(60))
        val profile = LayerPlanner.parse(text.trim().substringAfter('|'))!!
        assertNull(LayerPlanner.engineRejects(profile, plan.objects[0].height, s.layerLimits()!!))
        assertEquals(plan.objects[0].plan.tops.toList(), LayerPlanner.engineTops(profile, plan.objects[0].height, s.layerLimits()!!))
        // The slice keeps the plan with its result, so the preview can be checked against it.
        s.slice(); while (s.state is SliceState.Running) yield()
        val done = s.state as SliceState.Done
        assertEquals(plan.objects.size, done.layers!!.objects.size)
        assertTrue(done.warnings.any { it.startsWith("ball: ") }, "the fake slicer printed one layer: ${done.warnings}")
    }

    @Test fun scalingAnObjectReplansItsLayersForTheNewHeight() = runBlocking {
        val s = Studio(host(), this); s.load().join()
        s.addSample("ball", LayerShapes.sphere(10f)); val o = s.scene.objects.single()
        s.setLayers(o.id, LayerHeights(Adaptive(1.0)))
        val before = s.layerPlan()!!.objects[0]
        o.scale = Vec3(1.5f, 1.5f, 1.5f); s.invalidate()
        val after = s.layerPlan()!!.objects[0]
        assertEquals(30.0, after.height, 0.01); assertEquals(after.height, after.plan.top, 1e-6)
        assertTrue(after.plan.count > before.plan.count)
        o.rotX = 90f; s.invalidate()
        assertEquals(after.height, s.layerPlan()!!.objects[0].plan.top, 1e-6, "a sphere is as tall on its side")
    }

    @Test fun badRangesStopTheSliceWithWhatToChange() = runBlocking {
        val s = Studio(host(), this); s.load().join()
        s.addSample("cube", Shapes.box(10f, 10f, 10f)); val o = s.scene.objects.single()
        s.setLayers(o.id, LayerHeights(ranges = listOf(HeightRange(2.0, 4.0, 0.4))))
        s.slice()
        val state = s.state
        assertTrue(state is SliceState.Failed && state.message.contains("outside this printer's 0.08–0.28 mm"), state.toString())
        assertTrue(jobs.isEmpty(), "nothing reached the slicer")
        // A height the printer allows slices.
        s.setLayers(o.id, LayerHeights(ranges = listOf(HeightRange(2.0, 4.0, 0.24))))
        assertTrue(s.layerPlan()!!.errors.isEmpty())
    }

    @Test fun aPrimeTowerMeansObjectsShareTheirLayers() = runBlocking {
        val s = Studio(host(), this); s.load().join()
        s.addSample("ball", LayerShapes.sphere(10f)); s.addSample("cube", Shapes.box(10f, 10f, 7f))
        s.setLayers(s.scene.objects[0].id, LayerHeights(Adaptive(1.0)))
        assertFalse(s.primeTower()); assertFalse(s.layerPlan()!!.shared)
        assertNull(s.layerPlan()!!.objects[1].profile, "alone, the cube keeps the engine's own layers")
        s.setFilament(1, s.filamentChoices.first())
        assertFalse(s.primeTower(), "a second filament no object uses builds no tower")
        s.scene.objects[1].filament = 1
        assertTrue(s.primeTower(), "two objects, two filaments: a tower")
        s.scene.objects[1].filament = 0
        s.set("enable_support", Setting.One("1")); s.set("support_filament", Setting.One("2"))
        assertTrue(s.primeTower(), "supports in another filament: a tower")
        s.set("support_filament", Setting.One("0")); assertFalse(s.primeTower(), "0: the object's own filament")
        s.set("support_filament", Setting.One("3")); assertFalse(s.primeTower(), "a filament the job doesn't have: no tower (checked on a phone)")
        s.set("support_filament", Setting.One("0"))
        s.set("enable_support", Setting.One("0")); s.set("timelapse_type", Setting.One("1"))
        assertTrue(s.primeTower(), "a smooth timelapse: a tower")
        val plan = s.layerPlan()!!
        assertTrue(plan.shared); assertTrue(plan.errors.isEmpty(), plan.errors.toString())
        val ball = plan.objects[0].plan; val cube = plan.objects[1].plan
        for (i in cube.tops.indices) assertEquals(ball.tops[i], cube.tops[i], 1e-12)
        assertEquals(7.0, cube.top, 1e-6)
        val lines = profileFile(s.job(plan)!!)!!.trim().lines()
        assertEquals(listOf("object_id=1", "object_id=2"), lines.map { it.substringBefore('|') })
        // Turning the prime tower off gives each object its own layers again.
        s.set("enable_prime_tower", Setting.One("0"))
        assertFalse(s.layerPlan()!!.shared)
    }

    @Test fun settingsTheEnginesRefuseAreCaughtBeforeSlicing() = runBlocking {
        val s = Studio(host(), this); s.load().join()
        s.addSample("ball", LayerShapes.sphere(10f)); s.setLayers(s.scene.objects[0].id, LayerHeights(Adaptive()))
        s.set("enable_support", Setting.One("1")); s.set("support_type", Setting.One("tree(auto)")); s.set("support_style", Setting.One("tree_organic"))
        assertTrue(s.layerPlan()!!.errors.any { "organic" in it })
        s.set("support_style", Setting.One("tree_hybrid"))
        assertTrue(s.layerPlan()!!.errors.isEmpty())
        s.set("initial_layer_print_height", Setting.One("0.3"))
        assertTrue(s.layerPlan()!!.errors.any { "first layer (0.3 mm)" in it }, s.layerPlan()!!.errors.toString())
        s.set("initial_layer_print_height", Setting.One("0.2"))
        // Uniform layers are never stopped by these checks: organic supports keep working without a profile.
        s.set("support_style", Setting.One("tree_organic")); s.setLayers(s.scene.objects[0].id, LayerHeights.UNIFORM)
        assertTrue(s.layerPlan()!!.errors.isEmpty())
    }

    @Test fun sharingCopiesOneObjectsSettingsToThePlate() = runBlocking {
        val s = Studio(host(), this); s.load().join()
        s.addSample("a", Shapes.box(10f, 10f, 10f)); s.addSample("b", Shapes.box(10f, 10f, 5f))
        val l = LayerHeights(Adaptive(0.3, 2, true), listOf(HeightRange(1.0, 2.0, 0.1)))
        s.setLayers(s.scene.objects[0].id, l); s.shareLayers(s.scene.objects[0].id)
        assertEquals(listOf(l, l), s.scene.objects.map { it.layers })
        s.duplicate(s.scene.objects[1].id)
        assertEquals(l, s.scene.objects.last().layers, "a copy keeps its layers")
    }

    // ---------- 3MF ----------

    @Test fun layerSettingsAndProfilesRoundTripThroughThe3mf() {
        val ball = LayerShapes.sphere(10f)
        val a = LayerHeights(Adaptive(0.7, 3, true), listOf(HeightRange(2.0, 3.5, 0.1)))
        val b = LayerHeights(ranges = listOf(HeightRange(0.0, 1.0, 0.12)))
        val objects = listOf(SceneObject("ball", ball, Mat4.identity(), a), SceneObject("plain", Shapes.box(5f, 5f, 5f), Mat4.identity()), SceneObject("cube", Shapes.box(5f, 5f, 5f), Mat4.identity(), b))
        val profile = listOf(0.0, 0.2, 0.15, 0.2, 0.2, 0.1, 20.0, 0.1)
        val bytes = ThreeMf.writePlain(objects, "Textured PEI Plate", listOf(profile, null, null))
        val entries = Zip.read(bytes)
        assertEquals("object_id=1|0.0;0.2;0.15;0.2;0.2;0.1;20.0;0.1\n", entries.getValue(LayerFiles.PROFILE).decodeToString())
        val back = ThreeMf.read(bytes)
        assertEquals(listOf(a, LayerHeights.UNIFORM, b), back.map { it.layers }, "Pandy's own settings win over the profile")
        // A file from Bambu Studio or OrcaSlicer: just the profile and ranges.
        val bambu = Zip.write(entries.filterKeys { it != LayerFiles.PANDY }.toList() + (LayerFiles.RANGES to """<?xml version="1.0" encoding="utf-8"?>
            <objects><object id="3"><range min_z="0" max_z="1.5"><option opt_key="extruder">0</option><option opt_key="layer_height">0.12</option></range>
            <range min_z="2" max_z="3"><option opt_key="wall_loops">3</option></range></object></objects>""".encodeToByteArray()))
        val read = ThreeMf.read(bambu).map { it.layers }
        assertEquals(LayerHeights(imported = profile), read[0])
        assertEquals(LayerHeights.UNIFORM, read[1])
        assertEquals(LayerHeights(ranges = listOf(HeightRange(0.0, 1.5, 0.12))), read[2], "only ranges that set a layer height")
    }

    @Test fun oneBadValueInPandysSettingsDropsOnlyItself() {
        val base = ThreeMf.writePlain(listOf(SceneObject("cube", Shapes.box(5f, 5f, 5f), Mat4.identity())))
        val json = """{"version":1,"objects":[{"id":1,"adaptive":{"quality":7,"smoothing":99,"keep_min":true},"ranges":[{"from":"x","to":2,"height":0.1},{"from":1,"to":"2","height":0.12}]}]}"""
        val read = ThreeMf.read(Zip.write(Zip.read(base).toList() + (LayerFiles.PANDY to json.encodeToByteArray()))).single().layers
        assertEquals(LayerHeights(Adaptive(1.0, 10, true), listOf(HeightRange(1.0, 2.0, 0.12))), read)
    }

    @Test fun brokenLayerFilesAreIgnoredNotFatal() {
        val base = ThreeMf.writePlain(listOf(SceneObject("cube", Shapes.box(5f, 5f, 5f), Mat4.identity())))
        val junk = listOf("garbage", "object_id=0|0;0.2;1;0.2;2;0.2", "object_id=1|0;0.2;1", "object_id=x|0;0.2;1;0.2;2;0.2", "object_id=1|0;0.2;2;0.2;1;0.2", "object_id=9|0;0.2;1;0.2;2;0.2")
        for (text in junk) {
            val bytes = Zip.write(Zip.read(base).toList() + (LayerFiles.PROFILE to text.encodeToByteArray()) + (LayerFiles.PANDY to "{not json".encodeToByteArray()))
            assertEquals(LayerHeights.UNIFORM, ThreeMf.read(bytes).single().layers, text)
        }
    }

    @Test fun anImportedProfileIsFollowedAndReplannedForThePrinter() {
        // Bambu Studio's own export: a smooth profile with heights from 0.1 to 0.3 (beyond this printer's 0.28).
        val imported = listOf(0.0, 0.2, 0.2, 0.1, 5.0, 0.3, 10.0, 0.3)
        val l = LayerShapes.x1c
        val target = LayerPlanner.target(LayerHeights(imported = imported), 10.0, l)
        val p = LayerPlanner.plan(target, 10.0, l)
        LayerShapes.assertSound(p, 10.0, l)
        assertTrue(p.heights.drop(1).all { it <= l.max + 1e-9 }, "clamped to the printer")
        assertTrue(p.heights[1] < 0.12, "thin where the file is thin: ${p.heights[1]}")
        assertTrue(abs(p.heights[p.count / 2 + 5] - 0.28) < 1e-6 || p.heights[p.count / 2 + 5] > 0.2)
    }
}

class SliceRefusalTest {
    @Test fun theEnginesValidationReasonReplacesItsGenericMessage() {
        val generic = SliceOutcome(-51, "There are some incorrect slicing parameters in the 3mf. Please verify the slicing of all plates in Bambu Studio before uploading.")
        val log = listOf("[2026-12-14 08:45:43.694760] [0x0000713f1d75c780] [error]   got error when validate: The prime tower is only supported if all objects have the same variable layer height",
            "The prime tower is only supported if all objects have the same variable layer height", "run found error, return -51, exit...")
        assertEquals("The prime tower is only supported if all objects have the same variable layer height", Studio.failureReason(SliceRun(generic, 205, null, 1, log, null)))
        assertEquals(generic.message, Studio.failureReason(SliceRun(generic, 205, null, 1, listOf("other"), null)))
        // OrcaSlicer: the reason alone on the line before "run found error".
        val orca = listOf("[2026-12-14 08:50:20] [info] slicing", "The prime tower is only supported if all objects have the same variable layer height.", "run found error, return -51, exit...")
        assertEquals("The prime tower is only supported if all objects have the same variable layer height.", Studio.failureReason(SliceRun(generic, 205, null, 1, orca, null)))
        assertEquals(generic.message, Studio.failureReason(SliceRun(generic, 205, null, 1, listOf("[x] log", "run found error, return -51, exit..."), null)))
        assertNull(Studio.validateError("got error when validate:   "))
    }

    @Test fun aPluginThatThrowsStillShowsTheValidationReason() = runBlocking {
        val host = object : Platform by StudioTestHost() {
            override suspend fun slice(job: SliceJob, onLog: (String) -> Unit): SliceRun {
                onLog("[error] got error when validate: Some objects are too close; your extruder will collide with them.")
                throw IllegalStateException("There are some incorrect slicing parameters in the 3mf.")
            }
        }
        val s = Studio(host, this); s.load().join(); s.addSample("cube", Shapes.box(10f, 10f, 10f))
        s.slice(); while (s.state is SliceState.Running) yield()
        assertEquals(SliceState.Failed("Some objects are too close; your extruder will collide with them."), s.state)
    }
}

class LayerLimitsMissingTest {
    @Test fun customLayersWithoutALayerHeightStopTheSliceInsteadOfPrintingUniform() = runBlocking {
        val files = studioTestProfiles.toMutableMap()
        files["profiles/BBL/process/std.json"] = files.getValue("profiles/BBL/process/std.json").replace("\"layer_height\":\"0.2\",", "")
        val s = Studio(StudioTestHost(files), this); s.load().join()
        s.addSample("cube", Shapes.box(10f, 10f, 10f))
        assertNull(s.layerPlan(), "uniform: nothing to plan, the engine's own layers")
        s.setLayers(s.scene.objects[0].id, LayerHeights(Adaptive()))
        s.slice()
        assertTrue((s.state as SliceState.Failed).message.contains("layer height"))
    }
}

/** Regressions from the pull request's review. */
class LayerReviewTest {
    @Test fun whatIsLeftAboveAStepIsAlwaysSplittableIntoLegalLayers() {
        // 0.55 mm, 0.15 mm first layer, 0.12–0.18 mm: not 0.18 + 0.18 + a 0.04 mm sliver, but 3 x 0.133.
        val limits = LayerLimits(0.15, 0.18, 0.12, 0.18)
        val p = LayerPlanner.plan(LayerPlanner.target(LayerHeights(ranges = listOf(HeightRange(0.0, 0.55, 0.18))), 0.55, limits), 0.55, limits)
        LayerShapes.assertSound(p, 0.55, limits)
        assertEquals(4, p.count)
        val plate = LayerPlanner.plate(listOf(LayerInput("disc", 0.55, LayerPlanner.target(LayerHeights(ranges = listOf(HeightRange(0.0, 0.55, 0.18))), 0.55, limits), true)), limits, false)
        assertTrue(plate.errors.isEmpty(), plate.errors.toString())
    }

    @Test fun orcaTreeSupportsInTheirDefaultStyleAreOrganicSoTheyStopVariableLayers() = runBlocking {
        // Found on a phone: OrcaSlicer refused "Variable layer height is not supported with Organic supports." for a
        // tree support left on its default style, which Pandy didn't catch first.
        val orca = object : Platform by StudioTestHost() { override suspend fun engineInfo() = io.github.gccammelli.pandy.studio.slicer.EngineInfo("2.5.0", "e", "r", id = "orca", name = "OrcaSlicer") }
        val s = Studio(orca, this); s.load().join()
        s.addSample("cube", Shapes.box(10f, 10f, 10f)); s.setLayers(s.scene.objects[0].id, LayerHeights(ranges = listOf(HeightRange(2.0, 4.0, 0.1))))
        s.set("enable_support", Setting.One("1")); s.set("support_type", Setting.One("tree(auto)")); s.set("support_style", Setting.One("default"))
        assertTrue(s.layerPlan()!!.errors.any { "organic" in it }, s.layerPlan()!!.errors.toString())
        s.set("support_style", Setting.One("tree_slim")); assertTrue(s.layerPlan()!!.errors.isEmpty())
        // Bambu Studio's default tree style isn't organic.
        val b = Studio(StudioTestHost(), this); b.load().join()
        b.addSample("cube", Shapes.box(10f, 10f, 10f)); b.setLayers(b.scene.objects[0].id, LayerHeights(ranges = listOf(HeightRange(2.0, 4.0, 0.1))))
        b.set("enable_support", Setting.One("1")); b.set("support_type", Setting.One("tree(auto)")); b.set("support_style", Setting.One("default"))
        assertTrue(b.layerPlan()!!.errors.isEmpty())
    }

    @Test fun summedHeightsDontAddAStrayLayerBeforeARange() {
        // Found slicing on the phone: 24 layers of 0.2 mm sum to 4.7999999, and the range at 5 mm got two 0.1 mm layers.
        val settings = LayerHeights(ranges = listOf(HeightRange(5.0, 10.0, 0.1)))
        val p = LayerPlanner.plan(LayerPlanner.target(settings, 20.0, LayerShapes.x1c), 20.0, LayerShapes.x1c)
        assertEquals(125, p.count, "25 to 5 mm, 50 in the range, 50 above")
        assertTrue(p.heights.take(25).all { abs(it - 0.2) < 1e-9 })
    }

    @Test fun anObjectThinnerThanTheFirstLayerSharesAStackToo() = runBlocking {
        val s = Studio(StudioTestHost(), this); s.load().join()
        s.addSample("ball", LayerShapes.sphere(10f)); s.addSample("sticker", Shapes.box(10f, 10f, 0.1f))
        s.setLayers(s.scene.objects[0].id, LayerHeights(Adaptive(1.0)))
        s.set("timelapse_type", Setting.One("1"))
        val plan = s.layerPlan()!!
        assertTrue(plan.shared); assertTrue(plan.errors.isEmpty(), plan.errors.toString())
        val sticker = plan.objects[1]
        assertTrue(sticker.profile!!.size > 4, sticker.profile.toString())
        assertEquals(1, sticker.plan.count)
        val longest = plan.objects[0].profile!!
        assertEquals(longest.subList(0, sticker.profile!!.size), sticker.profile, "still a prefix of the tallest")
    }

    @Test fun aUniformObjectOnASharedStackReopensUniform() {
        val objects = listOf(SceneObject("ball", LayerShapes.sphere(10f), Mat4.identity(), LayerHeights(Adaptive())), SceneObject("cube", Shapes.box(5f, 5f, 5f), Mat4.identity()))
        val p = listOf(0.0, 0.2, 0.15, 0.2, 0.2, 0.1, 5.0, 0.1)
        val read = ThreeMf.read(ThreeMf.writePlain(objects, null, listOf(p + listOf(20.0, 0.1), p))).map { it.layers }
        assertEquals(listOf(LayerHeights(Adaptive()), LayerHeights.UNIFORM), read)
        // Another slicer's file with only the profile still imports it.
        val other = Zip.write(Zip.read(ThreeMf.writePlain(objects, null, listOf(null, p))).filterKeys { it != LayerFiles.PANDY }.toList())
        assertEquals(LayerHeights(imported = p), ThreeMf.read(other)[1].layers)
    }

    @Test fun aMalformedIdOrAnEmptyRecordLeavesTheRestAlone() {
        val p = listOf(0.0, 0.2, 0.15, 0.2, 0.2, 0.1, 5.0, 0.1)
        val base = Zip.read(ThreeMf.writePlain(listOf(SceneObject("a", Shapes.box(5f, 5f, 5f), Mat4.identity()), SceneObject("b", Shapes.box(5f, 5f, 5f), Mat4.identity())), null, listOf(p, null)))
        val json = """{"objects":[{"id":{"x":1},"adaptive":{}},{"id":[2]},{"id":1,"ranges":[{"from":0,"to":1,"height":"x"}]},{"id":2,"adaptive":{"quality":0.3}}]}"""
        val read = ThreeMf.read(Zip.write(base.filterKeys { it != LayerFiles.PANDY }.toList() + (LayerFiles.PANDY to json.encodeToByteArray()))).map { it.layers }
        assertEquals(LayerHeights(imported = p), read[0], "an unusable record doesn't wipe the engine profile")
        assertEquals(LayerHeights(Adaptive(0.3)), read[1])
    }

    @Test fun rangeAttributesAreReadByName() {
        val base = Zip.read(ThreeMf.writePlain(listOf(SceneObject("a", Shapes.box(5f, 5f, 5f), Mat4.identity()))))
        val xml = """<objects><object id="1"><range max_z="1.5" min_z="0.5"><option opt_key="layer_height">0.1</option></range></object></objects>"""
        val read = ThreeMf.read(Zip.write(base.toList() + (LayerFiles.RANGES to xml.encodeToByteArray()))).single().layers
        assertEquals(LayerHeights(ranges = listOf(HeightRange(0.5, 1.5, 0.1))), read)
        // An empty, self-closing range is not the start of the next one.
        val xml2 = """<objects><object id="1"><range min_z="0" max_z="1"/><range min_z="2" max_z="3"><option opt_key="layer_height">0.1</option></range></object></objects>"""
        val read2 = ThreeMf.read(Zip.write(base.toList() + (LayerFiles.RANGES to xml2.encodeToByteArray()))).single().layers
        assertEquals(LayerHeights(ranges = listOf(HeightRange(2.0, 3.0, 0.1))), read2)
    }

    @Test fun aSliceWithNoLayersAtAllIsReported() {
        val p = LayerShapes.adaptive(LayerShapes.sphere(10f))
        val plate = PlateLayers(listOf(ObjectLayers("ball", 20.0, p, LayerPlanner.profile(p, p.count, 20.0))), emptyList(), emptyList(), false)
        assertTrue(LayerPlanner.verify(emptyList(), plate, raft = false).single().startsWith("ball: none of its"))
    }
}
