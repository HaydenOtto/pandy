// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.layers

import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Shapes
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.*

/** Shapes and helpers the layer tests share. */
internal object LayerShapes {
    val x1c = LayerLimits(first = 0.2, layer = 0.2, min = 0.08, max = 0.28)

    fun sphere(r: Float = 10f, rings: Int = 90) = Shapes.lathe((0..rings).map { i -> val t = PI * i / rings; (r * sin(t)).toFloat().let { if (i == 0 || i == rings) 0f else it } to (r - r * cos(t)).toFloat() }, 64)
    fun cone(r: Float = 10f, h: Float = 20f) = Shapes.lathe(listOf(0f to 0f, r to 0f, 0f to h), 64)
    /** A 20 x 20 x 10 block with a 10 x 10 x 10 block on top: a flat step at 10 mm. */
    fun steps(): Mesh = Shapes.box(20f, 20f, 10f).merged(Shapes.box(10f, 10f, 10f).let { m -> Mesh(FloatArray(m.positions.size) { if (it % 3 == 2) m.positions[it] + 10f else m.positions[it] }, m.indices) })
    fun height(m: Mesh) = m.bounds().let { (it.max.z - it.min.z).toDouble() }

    fun input(name: String, mesh: Mesh, settings: LayerHeights, limits: LayerLimits = x1c): LayerInput {
        val h = height(mesh)
        return LayerInput(name, h, LayerPlanner.target(settings, h, limits, mesh.positions, mesh.indices), !settings.isUniform)
    }

    fun adaptive(mesh: Mesh, quality: Double = 0.5, limits: LayerLimits = x1c, smoothing: Int = 0, keepMin: Boolean = false): LayerPlan {
        val h = height(mesh)
        return LayerPlanner.plan(LayerPlanner.target(LayerHeights(Adaptive(quality, smoothing, keepMin)), h, limits, mesh.positions, mesh.indices), h, limits)
    }

    /** Every rule a plan must keep: first layer, limits, contiguous and ending on the top. */
    fun assertSound(plan: LayerPlan, height: Double, limits: LayerLimits, exactTop: Boolean = true) {
        assertEquals(limits.first, plan.heights[0], "first layer")
        for (i in 1 until plan.count) assertTrue(limits.allows(plan.heights[i]), "layer $i is ${plan.heights[i]} mm, outside ${limits.min}–${limits.max}")
        for (i in 1 until plan.count) assertEquals(plan.tops[i - 1] + plan.heights[i], plan.tops[i], 1e-12, "layers $i and ${i - 1} leave a gap or overlap")
        if (exactTop) assertEquals(height, plan.top, 1e-6, "the last layer ends on the top")
    }

    /** The engine, reading the profile the planner wrote, prints exactly the planned layers. */
    fun assertEngineReproduces(plan: LayerPlan, height: Double, limits: LayerLimits) {
        val profile = LayerPlanner.profile(plan, plan.count, height)
        assertNull(LayerPlanner.engineRejects(profile, height, limits), "engine would drop: $profile")
        val tops = LayerPlanner.engineTops(profile, height, limits)
        assertEquals(plan.count, tops.size, "layer count")
        for (i in tops.indices) assertEquals(plan.tops[i], tops[i], 1e-9, "layer $i")
        // The 3MF text reads back to the very same numbers.
        assertEquals(profile, LayerPlanner.parse(LayerPlanner.format(profile)))
    }
}

class LayerPlannerTest {
    private val l = LayerShapes.x1c

    // ---------- limits ----------

    @Test fun limitsFollowTheEngineDefaultsAndTheNarrowestNozzle() {
        val none = LayerLimits.of(listOf(0.4), listOf(0.0), listOf(0.0), 0.2, 0.2)
        assertEquals(0.07, none.min); assertEquals(0.3, none.max, 1e-12) // 0.75 x nozzle
        val h2d = LayerLimits.of(listOf(0.4, 0.6), listOf(0.08, 0.12), listOf(0.28, 0.42), 0.2, 0.2)
        assertEquals(0.12, h2d.min); assertEquals(0.28, h2d.max) // both nozzles can print every layer
        val tiny = LayerLimits.of(listOf(0.4), listOf(0.005), listOf(0.28), 0.2, 0.2)
        assertEquals(0.01, tiny.min) // the engines' floor
        val wide = LayerLimits.of(listOf(0.4), listOf(0.08), listOf(0.28), 0.32, 0.2)
        assertEquals(0.32, wide.max) // the process's own layer height is always allowed, as in the engines
        assertFailsWith<IllegalArgumentException> { LayerLimits(0.2, 0.2, 0.3, 0.1) }
        assertFailsWith<IllegalArgumentException> { LayerLimits(0.0, 0.2, 0.08, 0.28) }
        assertFailsWith<IllegalArgumentException> { LayerLimits(0.2, Double.NaN, 0.08, 0.28) }
    }

    // ---------- uniform ----------

    @Test fun uniformLayersAreWhatTheEnginePrintsWithoutAProfile() {
        val p = LayerPlanner.uniform(10.0, l)
        assertEquals(50, p.count); assertEquals(10.0, p.top, 1e-9)
        assertTrue(p.heights.all { abs(it - 0.2) < 1e-12 })
        // 10.1 mm: the engine adds a layer while its middle is below the top, so it ends at 10.2.
        assertEquals(10.2, LayerPlanner.uniform(10.1, l).top, 1e-9)
        assertEquals(10.0, LayerPlanner.uniform(10.09, l).top, 1e-9)
        assertEquals(1, LayerPlanner.uniform(0.1, l).count) // shorter than the first layer: one layer
    }

    @Test fun aPlateWithOnlyUniformObjectsGetsNoProfiles() {
        val plate = LayerPlanner.plate(listOf(LayerShapes.input("a", Shapes.box(10f, 10f, 10f), LayerHeights.UNIFORM)), l, shared = true)
        assertFalse(plate.custom); assertNull(plate.objects[0].profile); assertTrue(plate.errors.isEmpty()); assertTrue(plate.notes.isEmpty())
    }

    // ---------- adaptive ----------

    @Test fun aCubeHasVerticalWallsSoEveryLayerIsTheThickest() {
        val cube = Shapes.box(20f, 20f, 20f)
        val p = LayerShapes.adaptive(cube)
        LayerShapes.assertSound(p, 20.0, l)
        // Vertical walls: the maximum everywhere, but the last layers even out to land on the top.
        assertTrue(p.heights.drop(1).dropLast(2).all { abs(it - l.max) < 1e-9 }, p.heights.toList().toString())
        LayerShapes.assertEngineReproduces(p, 20.0, l)
    }

    @Test fun aSphereIsThinNearItsPolesAndThickAtItsEquator() {
        val sphere = LayerShapes.sphere(10f)
        val p = LayerShapes.adaptive(sphere, quality = 1.0)
        LayerShapes.assertSound(p, LayerShapes.height(sphere), l)
        fun at(z: Double) = p.heights[p.tops.indexOfFirst { it >= z }]
        assertTrue(at(19.9) <= 0.12, "top pole: ${at(19.9)}") // the last two layers split what is left to the top evenly
        assertEquals(l.min, at(0.5), 0.02, "bottom pole")
        assertTrue(at(10.0) > 0.2, "equator ${at(10.0)}")
        // Thinner towards the top: heights only shrink over the upper half (allowing the landing on the top).
        val upper = p.heights.indices.filter { p.bottom(it) > 10.5 && p.tops[it] < 19.0 }.map { p.heights[it] }
        assertTrue(upper.zipWithNext().all { (a, b) -> b <= a + 1e-9 }, upper.toString())
        LayerShapes.assertEngineReproduces(p, LayerShapes.height(sphere), l)
    }

    @Test fun aConeHasOneSlopeSoOneHeight() {
        val cone = LayerShapes.cone(10f, 20f) // slope: |n.z| = cos(atan(2)) about 0.447
        val p = LayerShapes.adaptive(cone, quality = 1.0)
        LayerShapes.assertSound(p, 20.0, l)
        val expected = (l.min / 0.4472136).coerceIn(l.min, l.max)
        val middle = p.heights.indices.filter { p.bottom(it) > 1.0 && p.tops[it] < 19.0 }.map { p.heights[it] }
        assertTrue(middle.all { abs(it - expected) < 0.005 }, "$expected vs $middle")
    }

    @Test fun qualityTradesLayersForTime() {
        val sphere = LayerShapes.sphere(10f)
        val fast = LayerShapes.adaptive(sphere, 0.0); val mid = LayerShapes.adaptive(sphere, 0.5); val fine = LayerShapes.adaptive(sphere, 1.0)
        assertTrue(fast.count < mid.count && mid.count < fine.count, "${fast.count} ${mid.count} ${fine.count}")
        assertTrue(fast.heights.drop(1).dropLast(2).all { abs(it - l.max) < 1e-9 }, "quality 0 is the fastest")
        for (p in listOf(fast, mid, fine)) LayerShapes.assertSound(p, LayerShapes.height(sphere), l)
    }

    @Test fun aFlatStepGetsALayerBoundary() {
        val steps = LayerShapes.steps()
        val p = LayerShapes.adaptive(steps)
        LayerShapes.assertSound(p, 20.0, l)
        assertTrue(p.tops.any { abs(it - 10.0) < 1e-9 }, "a boundary at the step: ${p.tops.toList()}")
    }

    @Test fun smoothingEvensOutJumpsAndKeepMinKeepsTheFinestLayers() {
        val steps = LayerShapes.steps() // vertical walls, then a flat top: no slope change, so use the sphere
        val sphere = LayerShapes.sphere(10f)
        fun jump(p: LayerPlan) = p.heights.drop(1).zipWithNext().maxOf { (a, b) -> abs(a - b) }
        val raw = LayerShapes.adaptive(sphere, 1.0); val smooth = LayerShapes.adaptive(sphere, 1.0, smoothing = 8)
        assertTrue(jump(smooth) <= jump(raw) + 1e-9, "${jump(smooth)} vs ${jump(raw)}")
        val keep = LayerShapes.adaptive(sphere, 1.0, smoothing = 8, keepMin = true)
        assertTrue(keep.count >= smooth.count, "keep-min never prints fewer, thicker layers")
        assertEquals(raw.thinnest, keep.thinnest, 1e-6)
        for (p in listOf(smooth, keep)) { LayerShapes.assertSound(p, 20.0, l); LayerShapes.assertEngineReproduces(p, 20.0, l) }
        LayerShapes.assertSound(LayerShapes.adaptive(steps, smoothing = 10), 20.0, l)
        assertFailsWith<IllegalArgumentException> { Adaptive(smoothing = 11) }
        assertFailsWith<IllegalArgumentException> { Adaptive(quality = 1.5) }
    }

    // ---------- ranges ----------

    @Test fun rangesAreExactAndLandOnTheirEnds() {
        val settings = LayerHeights(ranges = listOf(HeightRange(5.0, 10.0, 0.1), HeightRange(12.0, 12.9, 0.12)))
        val p = LayerPlanner.plan(LayerPlanner.target(settings, 20.0, l), 20.0, l)
        LayerShapes.assertSound(p, 20.0, l)
        for (edge in listOf(5.0, 10.0, 12.0, 12.9)) assertTrue(p.tops.any { abs(it - edge) < 1e-9 }, "boundary at $edge")
        for (i in p.heights.indices) {
            val mid = p.bottom(i) + p.heights[i] / 2
            if (mid in 5.0..10.0) assertEquals(0.1, p.heights[i], 1e-9)
            if (mid in 12.0..12.9) assertTrue(p.heights[i] <= 0.12 + 1e-9 && p.heights[i] >= l.min)
            if (mid < 5.0 && i > 0 || mid > 13.0) assertTrue(p.heights[i] <= 0.2 + 1e-9, "the process height elsewhere")
        }
        LayerShapes.assertEngineReproduces(p, 20.0, l)
    }

    @Test fun aRangeTheLimitsCantSplitIsNamedInTheNotes() {
        // 0.2 mm first layer, then 0.15 mm of a 0.1 mm range: one 0.15 mm layer, or two under the 0.08 mm minimum.
        val settings = LayerHeights(ranges = listOf(HeightRange(0.0, 0.35, 0.1)))
        val input = LayerInput("chip", 5.0, LayerPlanner.target(settings, 5.0, l), true, settings.ranges)
        val plate = LayerPlanner.plate(listOf(input), l, shared = false)
        assertTrue(plate.errors.isEmpty(), plate.errors.toString())
        assertTrue(plate.notes.single().startsWith("chip: the printer's limits can't split the 0.0–0.35 mm range"), plate.notes.toString())
        LayerShapes.assertSound(plate.objects[0].plan, 5.0, l)
    }

    @Test fun rangesWinOverAdaptive() {
        val cube = Shapes.box(20f, 20f, 20f)
        val settings = LayerHeights(Adaptive(1.0), listOf(HeightRange(0.0, 20.0, 0.12)))
        val p = LayerPlanner.plan(LayerPlanner.target(settings, 20.0, l, cube.positions, cube.indices), 20.0, l)
        assertTrue(p.heights.drop(1).all { it <= 0.12 + 1e-9 && it >= l.min - 1e-9 }, p.heights.toList().toString())
    }

    @Test fun rangeProblemsAreReportedWithTheirFix() {
        fun problems(vararg r: HeightRange) = LayerPlanner.problems("Cube", LayerHeights(ranges = r.toList()), 20.0, l)
        assertTrue(problems(HeightRange(1.0, 2.0, 0.5)).single().contains("outside this printer's 0.08–0.28 mm"))
        assertTrue(problems(HeightRange(1.0, 2.0, 0.05)).single().contains("outside"))
        assertTrue(problems(HeightRange(2.0, 1.0, 0.1)).single().contains("empty"))
        assertTrue(problems(HeightRange(25.0, 30.0, 0.1)).single().contains("above the object"))
        assertTrue(problems(HeightRange(1.0, 1.05, 0.1)).single().contains("thinner than one layer"))
        assertTrue(problems(HeightRange(1.0, 5.0, 0.1), HeightRange(4.0, 8.0, 0.12)).single().contains("overlap"))
        assertTrue(problems(HeightRange(1.0, 5.0, 0.1), HeightRange(5.0, 8.0, 0.12), HeightRange(18.0, 25.0, 0.2)).isEmpty())
    }

    // ---------- properties over many random cases ----------

    @Test fun everyPlanIsSoundAndTheEngineReproducesIt() {
        val rnd = Random(20261214)
        val shapes = listOf(LayerShapes.sphere(8f, 40), LayerShapes.cone(6f, 15f), Shapes.box(5f, 5f, 7f), LayerShapes.steps(), Shapes.torus(12f, 5f, 32, 16))
        repeat(400) { case ->
            val min = listOf(0.04, 0.05, 0.08, 0.1, 0.12, 0.16)[rnd.nextInt(6)]
            val max = min + listOf(0.1, 0.14, 0.2, 0.3)[rnd.nextInt(4)]
            val layer = (min + rnd.nextDouble() * (max - min))
            val first = listOf(min, layer, max, 0.2.coerceIn(min, max))[rnd.nextInt(4)]
            val limits = LayerLimits(first, layer, min, max)
            val mesh = shapes[case % shapes.size]
            val scale = 0.05f + rnd.nextFloat() * 6f
            val scaled = Mesh(FloatArray(mesh.positions.size) { if (it % 3 == 2) mesh.positions[it] * scale else mesh.positions[it] }, mesh.indices)
            val h = LayerShapes.height(scaled)
            val ranges = if (rnd.nextBoolean() && h > 2) listOf(HeightRange(h * 0.2, h * 0.5, min + rnd.nextDouble() * (max - min))) else emptyList()
            val settings = LayerHeights(if (rnd.nextBoolean()) Adaptive(rnd.nextDouble(), rnd.nextInt(11), rnd.nextBoolean()) else null, ranges)
            val p = LayerPlanner.plan(LayerPlanner.target(settings, h, limits, scaled.positions, scaled.indices), h, limits)
            val label = "case $case: h=$h $limits $settings"
            if (h <= first + min) { assertEquals(1, p.count, label); return@repeat }
            // Every layer within the limits, unless the limits can't split what's left (max < 2 x min): then the top
            // can't be reached exactly and the engine check below must catch it.
            val canLand = max >= 2 * min
            val sound = runCatching { LayerShapes.assertSound(p, h, limits); LayerShapes.assertEngineReproduces(p, h, limits) }
            if (canLand) sound.onFailure { throw AssertionError("$label: ${it.message}", it) }
            else if (p.heights.drop(1).any { !limits.allows(it) }) {
                // Narrow limits (max under twice min) can leave no way to land on the top within them: then the plate
                // check must stop the slice rather than send a layer the nozzle can't print.
                val target = LayerPlanner.target(settings, h, limits, scaled.positions, scaled.indices)
                val plate = LayerPlanner.plate(listOf(LayerInput("o", h, target, true)), limits, shared = false)
                assertTrue(plate.errors.isNotEmpty(), "$label: a layer outside the limits must be refused")
            }
        }
    }

    @Test fun sharedStacksHoldForManyRandomPlates() {
        val rnd = Random(7)
        val shapes = listOf(LayerShapes.sphere(8f, 40), LayerShapes.cone(6f, 15f), Shapes.box(5f, 5f, 7f), LayerShapes.steps())
        repeat(150) { case ->
            val limits = listOf(LayerShapes.x1c, LayerLimits(0.1, 0.1, 0.04, 0.14), LayerLimits(0.3, 0.3, 0.12, 0.42))[case % 3]
            val inputs = (0 until 2 + rnd.nextInt(4)).map { i ->
                val m = shapes[rnd.nextInt(shapes.size)]; val k = 0.1f + rnd.nextFloat() * 3f
                val mesh = Mesh(FloatArray(m.positions.size) { if (it % 3 == 2) m.positions[it] * k else m.positions[it] }, m.indices)
                LayerShapes.input("o$i", mesh, if (rnd.nextBoolean()) LayerHeights(Adaptive(rnd.nextDouble(), rnd.nextInt(5))) else LayerHeights.UNIFORM, limits)
            }
            val plate = LayerPlanner.plate(inputs, limits, shared = true)
            if (!plate.custom) return@repeat
            assertTrue(plate.errors.isEmpty(), "case $case: ${plate.errors}")
            val longest = plate.objects.maxBy { it.profile!!.size }.profile!!
            val tallest = plate.objects.maxBy { it.plan.count }.plan
            for (o in plate.objects) {
                assertEquals(longest.subList(0, o.profile!!.size), o.profile, "case $case ${o.name}")
                assertEquals(o.plan.tops.toList(), LayerPlanner.engineTops(o.profile!!, o.height, limits), "case $case ${o.name}")
                for (i in o.plan.tops.indices) assertEquals(tallest.tops[i], o.plan.tops[i], 1e-12)
                assertTrue(abs(o.plan.top - o.height) <= tallest.thickest / 2 + 1e-9, "case $case ${o.name}: within half a layer of its top")
            }
        }
    }

    // ---------- several objects ----------

    @Test fun withoutAPrimeTowerEachObjectKeepsItsOwnLayers() {
        val sphere = LayerShapes.sphere(10f); val cube = Shapes.box(10f, 10f, 12.3f)
        val plate = LayerPlanner.plate(listOf(LayerShapes.input("ball", sphere, LayerHeights(Adaptive(1.0))), LayerShapes.input("cube", cube, LayerHeights.UNIFORM)), l, shared = false)
        assertTrue(plate.errors.isEmpty(), plate.errors.toString()); assertFalse(plate.shared)
        assertNotNull(plate.objects[0].profile); assertNull(plate.objects[1].profile) // the cube keeps the engine's own layers
        assertEquals(LayerPlanner.uniform(12.3, l).tops.toList(), plate.objects[1].plan.tops.toList())
        LayerShapes.assertSound(plate.objects[0].plan, 20.0, l)
    }

    @Test fun withAPrimeTowerAllObjectsShareOneStackEndingOnEachTop() {
        val sphere = LayerShapes.sphere(10f); val cube = Shapes.box(10f, 10f, 12.3f); val short = Shapes.box(5f, 5f, 3.33f)
        val inputs = listOf(LayerShapes.input("ball", sphere, LayerHeights(Adaptive(1.0))), LayerShapes.input("cube", cube, LayerHeights(ranges = listOf(HeightRange(4.0, 6.0, 0.1)))),
            LayerShapes.input("short", short, LayerHeights.UNIFORM))
        val plate = LayerPlanner.plate(inputs, l, shared = true)
        assertTrue(plate.errors.isEmpty(), plate.errors.toString()); assertTrue(plate.shared); assertTrue(plate.notes.single().contains("prime tower"))
        val tallest = plate.objects.maxBy { it.plan.count }.plan
        for (o in plate.objects) {
            assertNotNull(o.profile, "${o.name}: every object needs the shared profile, uniform ones too")
            for (i in o.plan.tops.indices) assertEquals(tallest.tops[i], o.plan.tops[i], 1e-12, "${o.name} layer $i: a prefix of the shared stack")
            assertEquals(o.height, o.plan.top, 1e-6, "${o.name} ends on its own top")
            val tops = LayerPlanner.engineTops(o.profile!!, o.height, l)
            assertEquals(o.plan.tops.toList().size, tops.size, o.name)
            assertNull(LayerPlanner.engineRejects(o.profile!!, o.height, l), o.name)
        }
        // OrcaSlicer compares the profiles themselves, number for number: each must be the start of the tallest one's.
        val longest = plate.objects.maxBy { it.profile!!.size }.profile!!
        for (o in plate.objects) assertEquals(longest.subList(0, o.profile!!.size), o.profile, "${o.name}: a prefix of the tallest object's profile")
        // Where the cube asks for 0.1 mm, everything prints 0.1 mm; the shared stack is never thicker than any object asks.
        for (i in tallest.heights.indices) { val mid = tallest.bottom(i) + tallest.heights[i] / 2; if (mid in 4.0..6.0) assertEquals(0.1, tallest.heights[i], 1e-9) }
        val alone = LayerShapes.adaptive(sphere, 1.0)
        assertTrue(tallest.count >= alone.count, "the shared stack is at least as fine as the ball on its own")
    }

    @Test fun aTopThatCannotBeLandedOnStillGivesThePrefixTheEnginePrints() {
        // Two objects a third of a minimum layer apart in height: the shorter top can't get its own boundary.
        val a = Shapes.box(10f, 10f, 10f); val b = Shapes.box(10f, 10f, 10.03f)
        val plate = LayerPlanner.plate(listOf(LayerShapes.input("a", a, LayerHeights(Adaptive(0.5))), LayerShapes.input("b", b, LayerHeights.UNIFORM)), l, shared = true)
        assertTrue(plate.errors.isEmpty(), plate.errors.toString())
        val longest = plate.objects.maxBy { it.profile!!.size }.profile!!
        for (o in plate.objects) {
            val tops = LayerPlanner.engineTops(o.profile!!, o.height, l)
            assertEquals(o.plan.tops.toList(), tops, o.name)
            assertEquals(longest.subList(0, o.profile!!.size), o.profile, o.name)
            assertTrue(abs(o.plan.top - o.height) < l.max / 2 + 1e-9, "${o.name} ends within half a layer of its top, as uniform layers do")
        }
    }

    @Test fun anObjectTooShortForASecondLayerKeepsTheEnginesOwnLayers() {
        // 0.25 mm with 0.08 mm process layers: the engine adds a second layer, so the plan must say so too.
        val limits = LayerLimits(0.2, 0.08, 0.08, 0.28)
        val chip = Shapes.box(10f, 10f, 0.25f)
        val plate = LayerPlanner.plate(listOf(LayerShapes.input("chip", chip, LayerHeights(Adaptive()), limits)), limits, shared = false)
        assertNull(plate.objects[0].profile)
        assertEquals(LayerPlanner.uniform(0.25, limits).tops.toList(), plate.objects[0].plan.tops.toList())
        assertEquals(2, plate.objects[0].plan.count)
    }

    @Test fun aModelInTheWrongUnitsIsRefusedNotAllocated() {
        val huge = 1e7
        val t = LayerPlanner.target(LayerHeights(Adaptive()), huge, l, Shapes.box(1f, 1f, 1e7f).positions, Shapes.box(1f, 1f, 1e7f).indices)
        assertTrue(t.values.size <= (LayerPlanner.MAX_HEIGHT / LayerPlanner.BIN).toInt() + 1)
        assertTrue(LayerPlanner.problems("Tower", LayerHeights(Adaptive()), huge, l).single().contains("taller than any printer"))
        assertTrue(LayerPlanner.problems("Tower", LayerHeights.UNIFORM, huge, l).isEmpty(), "uniform objects are the engine's business")
    }

    // ---------- the 3MF text and the G-code check ----------

    @Test fun numbersAreWrittenAsPlainDecimalsThatReadBackExactly() {
        for (v in listOf(0.0, 0.2, 0.1 + 0.2, 1e-5, -2.5e-7, 1e21, 1.5e300, 12345678.9, 1.234567891e11, 1.0E-4 * 3, 123.456789012345, 0.07999999999999999)) {
            val s = LayerPlanner.formatNumber(v)
            assertFalse('E' in s || 'e' in s, s); assertEquals(v, s.toDouble(), s)
        }
        assertNull(LayerPlanner.parse("0;0.2;1"))
        assertNull(LayerPlanner.parse("0;0.2;x;0.2"))
        assertEquals(listOf(0.0, 0.2, 5.0, 0.2), LayerPlanner.parse("0;0.2;5;0.2"))
    }

    @Test fun theEngineCheckCatchesProfilesBambuStudioWouldDrop() {
        val good = listOf(0.0, 0.2, 0.15, 0.2, 0.2, 0.1, 10.0, 0.1)
        assertNull(LayerPlanner.engineRejects(good, 10.0, l))
        assertEquals("does not end at the object's top", LayerPlanner.engineRejects(good, 10.01, l))
        assertEquals("does not start with the first layer", LayerPlanner.engineRejects(listOf(0.0, 0.24, 0.15, 0.2, 0.2, 0.1, 10.0, 0.1), 10.0, l))
        assertEquals("has a layer beyond the printer's limits", LayerPlanner.engineRejects(listOf(0.0, 0.2, 0.15, 0.2, 0.2, 0.3, 10.0, 0.3), 10.0, l))
        assertEquals("too few points", LayerPlanner.engineRejects(listOf(0.0, 0.2, 10.0, 0.2), 10.0, l))
        assertEquals("is not in height order", LayerPlanner.engineRejects(listOf(0.0, 0.2, 5.0, 0.2, 4.0, 0.1, 10.0, 0.1), 10.0, l))
    }

    @Test fun theGcodeCheckFindsLayersTheSlicerDidNotPrint() {
        val p = LayerShapes.adaptive(LayerShapes.sphere(10f))
        val plate = PlateLayers(listOf(ObjectLayers("ball", 20.0, p, LayerPlanner.profile(p, p.count, 20.0))), emptyList(), emptyList(), false)
        val rounded = p.tops.map { kotlin.math.round(it * 1000) / 1000 } // Bambu writes three decimals
        assertTrue(LayerPlanner.verify(rounded, plate, raft = false).isEmpty())
        val uniform = LayerPlanner.uniform(20.0, l).tops.toList()
        assertTrue(LayerPlanner.verify(uniform, plate, raft = false).single().startsWith("ball: "))
        assertTrue(LayerPlanner.verify(uniform, plate, raft = true).isEmpty())
    }
}
