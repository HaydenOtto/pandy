// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import io.github.gccammelli.pandy.studio.ui.StudioTestHost
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Studio printing one object after another: the plate check before slicing, arranging for it, and the job. */
class StudioSequenceTest {
    private fun loaded(p: Platform = StudioTestHost()) = runBlocking { Studio(p, this).also { it.load().join() } }

    private fun twoCubes(s: Studio, gap: Float, first: Float = 10f, second: Float = 10f) {
        s.addSample("Cube", Shapes.box(10f, 10f, first)); s.addSample("Cube", Shapes.box(10f, 10f, second))
        val (a, b) = s.scene.objects
        a.x = 40f; a.y = 60f; b.x = 40f + 10f + gap; b.y = 60f
        s.scene.touch(); s.invalidate()
    }

    /** The engine's schema has the first-layer scan option (Bambu Studio's does). */
    private val withScan = StudioTestHost(io.github.gccammelli.pandy.studio.ui.studioTestProfiles +
        ("pandy/schema.json" to """{"scan_first_layer":{"type":"coBool"},"print_sequence":{"type":"coEnum","enum":["by layer","by object"]}}"""))

    @Test fun printingByLayerNeedsNoRoom() {
        val s = loaded(withScan)
        twoCubes(s, gap = 5f)
        assertFalse(s.byObject)
        assertEquals(emptyList(), s.sequenceProblems())
        assertFalse(s.job()!!.processOverrides.containsKey("scan_first_layer"))
    }

    @Test fun byObjectObjectsTooCloseAreNamedAndSlicingIsRefused() {
        val s = loaded()
        twoCubes(s, gap = 30f)
        s.set("print_sequence", Setting.One("by object")); s.set("skirt_loops", Setting.One("0"))
        assertTrue(s.byObject)
        val p = s.sequenceProblems()
        assertEquals(1, p.size, "$p")
        assertTrue(p.single().startsWith("Cube (1) and Cube (2) are 30 mm apart; printing one after the other needs 67.8 mm"), p.single())
        s.slice()
        assertTrue((s.state as SliceState.Failed).message.startsWith("Can't print one object after another: Cube (1) and Cube (2)"))
    }

    @Test fun farEnoughApartSlicesWithoutTheFirstLayerScan() {
        val s = loaded(withScan)
        twoCubes(s, gap = 70f)
        s.set("print_sequence", Setting.One("by object")); s.set("skirt_loops", Setting.One("0"))
        assertEquals(emptyList(), s.sequenceProblems())
        val job = s.job()!!
        assertEquals(Setting.One("0"), job.processOverrides["scan_first_layer"])
        // The printer's profile goes as the plugin has it: it refuses a job whose printer profile differs.
        assertFalse(job.printerIncludes.containsKey("scan_first_layer"))
        // Not shown as a change of the user's, and an engine without the option gets none.
        assertFalse("scan_first_layer" in s.overrides)
        val plain = loaded()
        twoCubes(plain, gap = 70f); plain.set("print_sequence", Setting.One("by object"))
        assertFalse(plain.job()!!.processOverrides.containsKey("scan_first_layer"))
    }

    @Test fun whatThePresetLeavesOutIsTheEnginesDefault() {
        // The test process sets no skirt or brim: Bambu Studio's defaults are one skirt loop round each object,
        // 2 mm out, and an automatic brim of no set width.
        val s = loaded()
        twoCubes(s, gap = 69f)
        s.set("print_sequence", Setting.One("by object"))
        assertTrue(s.sequenceProblems().single().contains("needs 70.2 mm"), s.sequenceProblems().single())
        s.set("skirt_loops", Setting.One("0"))
        assertEquals(emptyList(), s.sequenceProblems())
        s.set("brim_width", Setting.One("3"))
        assertTrue(s.sequenceProblems().single().contains("needs 70.8 mm"), s.sequenceProblems().single())
    }

    @Test fun aBrimOrSkirtNeedsMoreRoom() {
        val s = loaded()
        twoCubes(s, gap = 70f)
        s.set("print_sequence", Setting.One("by object")); s.set("skirt_loops", Setting.One("0"))
        s.set("brim_type", Setting.One("outer_only")); s.set("brim_width", Setting.One("5"))
        assertTrue(s.sequenceProblems().single().contains("needs 72.8 mm"))
        s.set("brim_type", Setting.One("no_brim"))
        assertEquals(emptyList(), s.sequenceProblems())
        s.set("skirt_per_object", Setting.One("1")); s.set("skirt_loops", Setting.One("2")); s.set("skirt_height", Setting.One("1")); s.set("skirt_distance", Setting.One("3"))
        assertEquals(1, s.sequenceProblems().size)
    }

    @Test fun aTallObjectFirstIsRefusedAndArrangeFixesTheOrderAndRoom() {
        val s = loaded()
        twoCubes(s, gap = 20f, first = 60f, second = 10f)
        s.set("print_sequence", Setting.One("by object")); s.set("skirt_loops", Setting.One("0"))
        val p = s.sequenceProblems()
        assertEquals(2, p.size, "$p")
        assertTrue(p.any { it.contains("is 60 mm tall; the gantry rod") })
        s.arrange()
        assertEquals(emptyList(), s.sequenceProblems())
        // The tall cube now prints last, and the two stand the toolhead's reach apart.
        assertEquals(listOf(10f, 60f), s.scene.objects.map { kotlin.math.round(it.worldBounds().size.z) })
        val (a, b) = s.scene.objects.map { it.worldBounds() }
        assertTrue(maxOf(b.min.x - a.max.x, a.min.x - b.max.x, b.min.y - a.max.y, a.min.y - b.max.y) >= 68f)
        assertEquals(emptyList(), s.scene.outside())
    }

    @Test fun addingObjectsByObjectSpacesThemOut() {
        val s = loaded()
        s.set("print_sequence", Setting.One("by object")); s.set("skirt_loops", Setting.One("0"))
        s.addSample("Cube", Shapes.box(10f, 10f, 10f)); s.addSample("Gear", Shapes.gear())
        assertEquals(emptyList(), s.sequenceProblems())
        s.duplicate(s.scene.objects.first().id)
        assertEquals(emptyList(), s.sequenceProblems())
    }

    /**
     * Arrange by object always gives a plate the check passes, whenever the objects fit on the bed: random sizes,
     * turns and heights (the tallest above the rod, printed last), from two objects up to a full bed.
     */
    @Test fun arrangedPlatesAlwaysPass() {
        val r = kotlin.random.Random(143)
        var full = 0; var checked = 0
        repeat(60) { round ->
            val s = loaded()
            s.set("print_sequence", Setting.One("by object"))
            if (round % 2 == 0) { s.set("brim_type", Setting.One("outer_only")); s.set("brim_width", Setting.One("5")) }
            val n = 2 + r.nextInt(9)
            repeat(n) { i ->
                val h = if (i == n - 1 && r.nextBoolean()) 120f else r.nextFloat() * 30f + 2f
                s.addSample("o$i", Shapes.box(r.nextFloat() * 30f + 5f, r.nextFloat() * 30f + 5f, h))
                s.scene.objects.last().rotZ = r.nextFloat() * 90f
            }
            s.arrange()
            if (s.scene.outside().isNotEmpty()) { full++; return@repeat }
            checked++
            assertEquals(emptyList(), s.sequenceProblems(fresh = true), "round $round, $n objects")
            assertEquals(s.scene.objects.maxOf { it.worldBounds().size.z }, s.scene.objects.last().worldBounds().size.z)
        }
        assertTrue(checked > 25 && full > 3, "checked $checked, overflowing $full")
    }

    @Test fun aFullBedByObject() {
        // Nine 10 mm cubes fit an X1's plate 3 by 3 at the toolhead's reach; the arranged plate passes.
        val s = loaded()
        s.set("print_sequence", Setting.One("by object")); s.set("skirt_loops", Setting.One("0")); s.set("brim_type", Setting.One("no_brim"))
        repeat(9) { s.addSample("c$it", Shapes.box(10f, 10f, 10f)) }
        s.arrange()
        assertEquals(emptyList(), s.scene.outside())
        assertEquals(emptyList(), s.sequenceProblems(fresh = true))
        // A tenth does not fit: the plate says so rather than packing them closer.
        s.addSample("c9", Shapes.box(10f, 10f, 10f)); s.arrange()
        assertTrue(s.scene.outside().isNotEmpty() || s.sequenceProblems(fresh = true).isEmpty())
    }

    @Test fun arrangeKeepsTallObjectsOutOfTheRodsWay() {
        // Two 60 mm cubes: in one row the rod would pass over the first while the second prints. Arrange puts the
        // second in a row of its own, apart in Y.
        val s = loaded()
        s.set("print_sequence", Setting.One("by object")); s.set("skirt_loops", Setting.One("0")); s.set("brim_type", Setting.One("no_brim"))
        s.addSample("a", Shapes.box(10f, 10f, 60f)); s.addSample("b", Shapes.box(10f, 10f, 60f)); s.addSample("c", Shapes.box(10f, 10f, 10f))
        s.arrange()
        assertEquals(emptyList(), s.scene.outside())
        assertEquals(emptyList(), s.sequenceProblems(fresh = true))
    }

    @Test fun clearingThePlateClearsTheBanner() {
        val s = loaded()
        twoCubes(s, gap = 20f)
        s.set("print_sequence", Setting.One("by object"))
        assertTrue(s.sequenceProblems().isNotEmpty())
        s.scene.objects.clear(); s.scene.touch(); s.invalidate()
        assertEquals(emptyList(), s.sequenceProblems())
    }

    @Test fun byLayerArrangeKeepsItsSpacing() {
        val s = loaded()
        s.addSample("a", Shapes.box(10f, 10f, 10f)); s.addSample("b", Shapes.box(10f, 10f, 10f))
        s.arrange()
        val (a, b) = s.scene.objects.map { it.worldBounds() }
        assertEquals(8f, maxOf(b.min.x - a.max.x, a.min.x - b.max.x), 0.01f)
    }

    @Test fun theCheckFollowsEveryChange() {
        val s = loaded()
        twoCubes(s, gap = 70f)
        s.set("print_sequence", Setting.One("by object")); s.set("skirt_loops", Setting.One("0"))
        assertEquals(emptyList(), s.sequenceProblems())
        s.scene.objects[1].x -= 20f; s.scene.touch()
        assertEquals(1, s.sequenceProblems().size)
        s.scene.objects[1].rotZ = 45f; s.scene.touch()
        assertEquals(1, s.sequenceProblems().size)
        s.reset("print_sequence")
        assertEquals(emptyList(), s.sequenceProblems())
    }

    @Test fun theSlicedFileIsCheckedToo() = runBlocking {
        // A slicer that ignores the plate and returns G-code printing two objects too close: the preview refuses it.
        val bad = io.github.gccammelli.pandy.studio.slicer.Plates.slice(listOf(
            io.github.gccammelli.pandy.studio.slicer.Plates.box("a", 20.0, 20.0, 10.0, 10.0, 20.0),
            io.github.gccammelli.pandy.studio.slicer.Plates.box("b", 60.0, 20.0, 10.0, 10.0, 10.0)))
        val host = object : Platform by StudioTestHost() {
            override suspend fun slice(job: SliceJob, onLog: (String) -> Unit) = SliceRun(io.github.gccammelli.pandy.studio.slicer.SliceOutcome(0, "Success."), 0,
                io.github.gccammelli.pandy.studio.io.Zip.write(listOf("Metadata/plate_1.gcode" to bad.encodeToByteArray())), 1, emptyList(), null)
        }
        val s = Studio(host, this); s.load().join()
        s.addSample("Cube", Shapes.box(10f, 10f, 10f))
        s.slice()
        while (s.state is SliceState.Running) kotlinx.coroutines.yield()
        val done = s.state as SliceState.Done
        assertTrue(done.warnings.any { it.contains("the toolhead, 68 mm round the nozzle") }, "${done.warnings}")
    }
}
