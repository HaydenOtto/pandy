// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.model.P2
import io.github.gccammelli.pandy.studio.model.Planar
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A plate of objects printed in order, and a small slicer that prints it by object (walls only). */
internal object Plates {
    val X1 = Clearance.KNOWN.getValue("Bambu Lab X1 Carbon")

    fun box(name: String, x: Double, y: Double, sx: Double, sy: Double, h: Double) =
        Footprint(name, listOf(P2(x, y), P2(x + sx, y), P2(x + sx, y + sy), P2(x, y + sy)), h)

    const val HEADER = "; HEADER_BLOCK_START\n; CONFIG_BLOCK_START\n; printer_model = Bambu Lab X1 Carbon\n" +
        "; printable_area = 0x0,256x0,256x256,0x256\n; print_sequence = by object\n; CONFIG_BLOCK_END\n" +
        "G28\nM1002 gcode_claim_action : 2\nG29\nG90\nM83\nG1 Z5 F600\nG1 X128 Y-2 F3000\nG1 Z0.3\nG1 X200 E10\nG1 Z2\n"

    /**
     * G-code for [objects] printed one after another: each layer a loop round the object's outline, [layer] mm apart.
     * Between objects the head lifts to [safeZ] of what is printed (the tallest so far, plus 0.4 mm, as Bambu Studio
     * does), then travels to the next object's centre and drops to its first layer.
     */
    fun slice(objects: List<Footprint>, layer: Double = 1.0, safeZ: (done: List<Footprint>, last: Footprint) -> Double = { done, _ -> done.maxOf { it.height } + 0.4 }): String {
        val out = StringBuilder(HEADER)
        val done = mutableListOf<Footprint>()
        for ((i, o) in objects.withIndex()) {
            val c = P2(o.hull.sumOf { it.x } / o.hull.size, o.hull.sumOf { it.y } / o.hull.size)
            if (done.isNotEmpty()) out.append("G1 Z${f(safeZ(done, done.last()))}\n")
            out.append("G1 X${f(c.x)} Y${f(c.y)} F30000\n")
            var z = min(0.2, o.height)
            while (true) {
                out.append("; CHANGE_LAYER\n; start printing object, unique label id: ${i + 10}\nG1 Z${f(z)}\n")
                out.append("G1 X${f(o.hull[0].x)} Y${f(o.hull[0].y)}\n")
                for (p in o.hull.drop(1) + o.hull[0]) out.append("G1 X${f(p.x)} Y${f(p.y)} E0.5\n")
                out.append("G1 X${f(c.x)} Y${f(c.y)}\n; stop printing object, unique label id: ${i + 10}\n")
                if (z >= o.height - 1e-9) break
                z = min(o.height, z + layer)
            }
            done += o
        }
        out.append("G1 Z${f(done.maxOf { it.height } + 0.5)}\nG1 X65 Y245 F12000\nM104 S0\n")
        return out.toString()
    }

    private fun f(v: Double) = ((v * 1000).let { kotlin.math.round(it) } / 1000).toString()

    /**
     * Brute-force collision search, independent of the checks under test: every point the nozzle passes while printing
     * each object's walls, against points sampled over the objects printed before it. The toolhead is the model the
     * checks use: [Clearance.radius] round the nozzle above [Clearance.nozzleHeight], the bare nozzle's
     * [Clearance.NOZZLE_RADIUS] below that, the rod across the bed in Y, and nothing above the top of the toolhead.
     * A toolhead [shrink] mm smaller than the model is used, to compare with checks that allow so much.
     */
    fun collides(objects: List<Footprint>, c: Clearance, shrink: Double = 0.0, layer: Double = 1.0): Boolean {
        fun samples(h: List<P2>, step: Double): List<P2> {
            val edge = h.indices.flatMap { i -> val p = h[i]; val q = h[(i + 1) % h.size]; val n = max(1, (Planar.distance(p, q) / step).toInt()); (0 until n).map { t -> P2(p.x + (q.x - p.x) * t / n, p.y + (q.y - p.y) * t / n) } }
            return edge.ifEmpty { h }
        }
        for (k in 1 until objects.size) {
            val path = samples(objects[k].hull, 0.5)
            val zs = generateSequence(min(0.2, objects[k].height)) { z -> if (z >= objects[k].height - 1e-9) null else min(objects[k].height, z + layer) }.toList()
            for (j in 0 until k) {
                val other = samples(objects[j].hull, 0.5)
                val dMin = path.minOf { p -> other.minOf { q -> sqrt((p.x - q.x) * (p.x - q.x) + (p.y - q.y) * (p.y - q.y)) } }
                val dy = run {
                    val (a0, a1) = objects[k].hull.minOf { it.y } to objects[k].hull.maxOf { it.y }
                    val (b0, b1) = objects[j].hull.minOf { it.y } to objects[j].hull.maxOf { it.y }
                    max(0.0, max(b0 - a1, a0 - b1))
                }
                val h = objects[j].height
                val z = zs.first() // the lowest the nozzle goes beside it: every check is worst there
                if (h > z + c.heightToLid) return true
                if (h > z + c.heightToRod && dy < c.distToRod - shrink) return true
                if (h > z + c.nozzleHeight && dMin < c.radius - shrink) return true
                if (h > z + 1.75 && dMin < Clearance.NOZZLE_RADIUS - shrink) return true
            }
        }
        return false
    }
}

class SequentialPlateTest {
    private val x1 = Plates.X1
    private fun names(p: List<Footprint>) = p.map { it.name }

    @Test fun noObjectsOrOneIsAlwaysFine() {
        assertEquals(emptyList(), SequentialPlate.check(emptyList(), x1))
        assertEquals(emptyList(), SequentialPlate.check(listOf(Plates.box("tall", 0.0, 0.0, 10.0, 10.0, 249.0)), x1))
    }

    @Test fun oneObjectTallerThanThePrinter() {
        // Bambu Studio checks height only with two or more objects (the slicer itself refuses a single one).
        val p = listOf(Plates.box("a", 0.0, 0.0, 10.0, 10.0, 10.0), Plates.box("b", 100.0, 0.0, 10.0, 10.0, 251.0))
        assertTrue(SequentialPlate.check(p, x1).single() is SequenceProblem.TooTall)
    }

    @Test fun distanceAtTheLimitEitherSide() {
        val need = x1.radius - SequentialPlate.SLACK // 67.8
        for ((gap, ok) in listOf(need to true, need + 1e-6 to true, need - 1e-6 to false, need - 0.1 to false, 200.0 to true)) {
            val p = listOf(Plates.box("a", 0.0, 0.0, 10.0, 10.0, 10.0), Plates.box("b", 10.0 + gap, 0.0, 10.0, 10.0, 10.0))
            val r = SequentialPlate.check(p, x1)
            assertEquals(ok, r.isEmpty(), "gap $gap: ${r.map { it.message(names(p)) }}")
            if (!ok) assertTrue((r.single() as SequenceProblem.TooClose).let { it.a == 0 && it.b == 1 && it.needed == need })
        }
    }

    @Test fun objectsLowerThanTheNozzleOnlyNeedTheNozzlesWidth() {
        val short = x1.nozzleHeight - 0.01
        val need = Clearance.NOZZLE_RADIUS - SequentialPlate.SLACK
        assertEquals(emptyList(), SequentialPlate.check(listOf(Plates.box("a", 0.0, 0.0, 10.0, 10.0, short), Plates.box("b", 10.0 + need, 0.0, 10.0, 10.0, short)), x1))
        assertEquals(1, SequentialPlate.check(listOf(Plates.box("a", 0.0, 0.0, 10.0, 10.0, short), Plates.box("b", 10.0 + need - 0.01, 0.0, 10.0, 10.0, short)), x1).size)
        // One object as tall as the nozzle, and every gap needs the toolhead's reach again.
        assertEquals(1, SequentialPlate.check(listOf(Plates.box("a", 0.0, 0.0, 10.0, 10.0, short), Plates.box("b", 10.0 + need, 0.0, 10.0, 10.0, x1.nozzleHeight)), x1).size)
    }

    @Test fun skirtAndBrimWidenTheGap() {
        val p = listOf(Plates.box("a", 0.0, 0.0, 10.0, 10.0, 10.0), Plates.box("b", 10.0 + 70.0, 0.0, 10.0, 10.0, 10.0))
        assertEquals(emptyList(), SequentialPlate.check(p, x1))
        assertEquals(1, SequentialPlate.check(p, x1, skirt = 3.0).size) // 67.8 + 3
        assertEquals(1, SequentialPlate.check(p, x1, brim = 2.5).size)  // 67.8 + 2.5
        assertEquals(emptyList(), SequentialPlate.check(p, x1, brim = 2.1))
        // A skirt wider than half the reach: each side keeps at least the whole skirt.
        assertEquals((SequentialPlate.check(p, x1, skirt = 80.0).single() as SequenceProblem.TooClose).needed, 160.0)
    }

    @Test fun rotatedObjectsUseTheirRealOutline() {
        // A 40 x 4 bar turned 45°: its bounding box would overlap the clearance, its outline does not.
        val a = 45.0 * kotlin.math.PI / 180
        val bar = listOf(P2(-20.0, -2.0), P2(20.0, -2.0), P2(20.0, 2.0), P2(-20.0, 2.0)).map { P2(100 + it.x * cos(a) - it.y * sin(a), 100 + it.x * sin(a) + it.y * cos(a)) }
        val other = Plates.box("b", 100.0 + 50.0, 100.0 - 60.0, 10.0, 10.0, 10.0)
        val p = listOf(Footprint("bar", bar, 10.0), other)
        val d = Planar.hullHull(bar, other.hull)
        assertEquals(d >= x1.radius - SequentialPlate.SLACK, SequentialPlate.check(p, x1).isEmpty())
        assertTrue(d < 80.0)
    }

    @Test fun earlierObjectsAreLimitedByTheRodWhenLevelInY() {
        val far = x1.radius + 1
        // Level in Y: the rod sweeps over the first while the second prints.
        val level = { h: Double -> listOf(Plates.box("first", 0.0, 0.0, 10.0, 10.0, h), Plates.box("second", 10.0 + far, 0.0, 10.0, 10.0, 5.0)) }
        assertEquals(emptyList(), SequentialPlate.check(level(x1.heightToRod), x1))
        val tooTall = SequentialPlate.check(level(x1.heightToRod + 0.01), x1).single() as SequenceProblem.TooTall
        assertEquals(x1.heightToRod, tooTall.limit); assertEquals(0, tooTall.index)
        assertTrue(tooTall.message(listOf("first", "second")).contains("gantry rod"))
        // Apart in Y by the rod's reach: only the toolhead's height limits it.
        val apart = { h: Double, dy: Double -> listOf(Plates.box("first", 0.0, 0.0, 10.0, 10.0, h), Plates.box("second", 0.0, 10.0 + dy, 10.0, 10.0, 5.0)) }
        assertEquals(emptyList(), SequentialPlate.check(apart(x1.heightToLid, max(far, x1.distToRod)), x1))
        assertEquals(x1.heightToLid, (SequentialPlate.check(apart(x1.heightToLid + 0.5, far), x1).single() as SequenceProblem.TooTall).limit)
        // The last object may be as tall as the printer, whatever is beside it.
        assertEquals(emptyList(), SequentialPlate.check(listOf(Plates.box("short", 0.0, 0.0, 10.0, 10.0, 5.0), Plates.box("tall", 10.0 + far, 0.0, 10.0, 10.0, 249.0)), x1))
    }

    @Test fun levelInYMeansTheWiderOfBothEnginesRules() {
        // On an X1 Bambu Studio counts objects level for the rod within 33 mm in Y, OrcaSlicer within 34 (half the
        // reach); on an A1, 56.5 and 36.5. Pandy takes the wider, so a plate passes here only if it passes both.
        assertEquals(34.0, SequentialPlate.rodReach(x1))
        assertEquals(56.5, SequentialPlate.rodReach(Clearance.KNOWN.getValue("Bambu Lab A1")))
        val plate = { dy: Double -> listOf(Plates.box("tall", 0.0, 0.0, 10.0, 10.0, x1.heightToRod + 5), Plates.box("behind", 10.0 + x1.radius + 1, 10.0 + dy, 10.0, 10.0, 5.0)) }
        assertEquals(1, SequentialPlate.check(plate(33.5), x1).size)
        assertEquals(emptyList(), SequentialPlate.check(plate(33.5), x1, rodReach = x1.distToRod)) // Bambu Studio's rule alone
        assertEquals(emptyList(), SequentialPlate.check(plate(34.5), x1))
    }

    @Test fun printOrderMatters() {
        val far = x1.radius + 1
        val tall = Plates.box("tall", 0.0, 0.0, 10.0, 10.0, 100.0); val short = Plates.box("short", 10.0 + far, 0.0, 10.0, 10.0, 5.0)
        assertEquals(emptyList(), SequentialPlate.check(listOf(short, tall), x1))
        assertEquals(1, SequentialPlate.check(listOf(tall, short), x1).size)
    }

    @Test fun manyObjects() {
        val far = x1.radius + 0.5
        val grid = (0 until 3).flatMap { r -> (0 until 3).map { c -> Plates.box("o$r$c", c * (10 + far), r * (10 + far), 10.0, 10.0, 20.0) } }
        assertEquals(emptyList(), SequentialPlate.check(grid, Clearance(far - 0.3, 34.0, 90.0, 33.0, 4.2, 250.0)))
        // With a little more reach every neighbour is too close (6 pairs across, 6 down); the diagonals stay clear.
        assertEquals(12, SequentialPlate.check(grid, x1.copy(radius = far + 0.5)).count { it is SequenceProblem.TooClose })
    }

    @Test fun messages() {
        val names = listOf("Cube", "Benchy")
        assertEquals("Cube and Benchy are 12.3 mm apart; printing one after the other needs 67.8 mm, or the toolhead hits the first.",
            SequenceProblem.TooClose(0, 1, 12.34, 67.8).message(names))
        assertEquals("Benchy is 40 mm tall; the printer allows 34 mm.", SequenceProblem.TooTall(1, 40.0, 34.0, "the printer").message(names))
        assertEquals(listOf(0, 1), SequenceProblem.TooClose(0, 1, 0.0, 1.0).objects)
    }

    @Test fun skirtAndBrimReach() {
        val base = mapOf("skirt_per_object" to "1", "skirt_loops" to "2", "skirt_height" to "1", "skirt_distance" to "3",
            "nozzle_diameter" to "0.4", "initial_layer_print_height" to "0.2", "initial_layer_line_width" to "0.5")
        // 3 + 1.5 * (0.5 - 0.2 * (1 - pi / 4)) + 0.25
        val expected = 3 + 1.5 * (0.5 - 0.2 * (1 - kotlin.math.PI / 4)) + 0.25
        assertTrue(kotlin.math.abs(SequentialPlate.skirtReach(base::get) - expected) < 1e-9)
        assertEquals(0.0, SequentialPlate.skirtReach((base + ("skirt_per_object" to "0"))::get))
        assertEquals(0.0, SequentialPlate.skirtReach((base + ("skirt_loops" to "0"))::get))
        assertEquals(0.0, SequentialPlate.skirtReach((base + ("skirt_height" to "0"))::get))
        // A draft shield counts as one loop; widths given as a share of the nozzle.
        val shield = SequentialPlate.skirtReach((base + ("skirt_loops" to "0") + ("draft_shield" to "enabled") + ("initial_layer_line_width" to "125%"))::get)
        assertTrue(kotlin.math.abs(shield - (3 + 0.5 * (0.5 - 0.2 * (1 - kotlin.math.PI / 4)) + 0.25)) < 1e-9)
        assertEquals(0.0, SequentialPlate.brimReach(mapOf("brim_type" to "no_brim")::get))
        assertEquals(0.0, SequentialPlate.brimReach(emptyMap<String, String>()::get))
        assertEquals(5.1, SequentialPlate.brimReach(mapOf("brim_type" to "auto_brim", "brim_width" to "5", "brim_object_gap" to "0.1")::get))
    }

    @Test fun skirtAndBrimOddValues() {
        assertEquals(0.0, SequentialPlate.brimReach(mapOf("brim_type" to "outer_only", "brim_width" to "inf")::get))
        val skirt = mapOf("skirt_per_object" to "1", "skirt_loops" to "1")
        assertEquals(0.0, SequentialPlate.skirtReach(skirt::get)) // no skirt_height
        assertEquals(0.0, SequentialPlate.skirtReach((skirt + ("skirt_height" to "1") + ("skirt_loops" to "-2") + ("draft_shield" to "enabled"))::get))
        assertTrue(SequentialPlate.skirtReach((skirt + ("skirt_height" to "1") + ("initial_layer_line_width" to "0") + ("line_width" to "-1"))::get) > 0)
        assertEquals(68.0, Clearance.of("Bambu Lab X1 Carbon", mapOf("extruder_clearance_max_radius" to ";")::get).radius)
    }

    @Test fun clearanceIsNeverLessSafeThanTheTable() {
        val values = mapOf("extruder_clearance_max_radius" to "10", "extruder_clearance_height_to_rod" to "300", "extruder_clearance_height_to_lid" to "300",
            "extruder_clearance_dist_to_rod" to "1", "nozzle_height" to "40", "printable_height" to "999")
        assertEquals(x1, Clearance.of("Bambu Lab X1 Carbon", values::get))
        // Values safer than the table are kept.
        assertEquals(x1.copy(radius = 80.0, heightToRod = 20.0), Clearance.of("Bambu Lab X1 Carbon", mapOf("extruder_clearance_max_radius" to "80", "extruder_clearance_height_to_rod" to "20")::get))
        // A printer Pandy does not know gets the widest reach and lowest limits of all.
        val unknown = Clearance.of("Some Other Printer") { null }
        assertEquals(Clearance.CAUTIOUS, unknown)
        assertTrue(Clearance.KNOWN.values.all { unknown.radius >= it.radius && unknown.heightToRod <= it.heightToRod && unknown.heightToLid <= it.heightToLid })
        assertEquals(Clearance.CAUTIOUS, Clearance.of(null, mapOf("extruder_clearance_max_radius" to "nonsense", "nozzle_height" to "-1")::get))
    }

    /**
     * Random plates: what the plate check lets through never collides (brute force, with Bambu Studio's 0.2 mm), and
     * every plate that collides by a clear margin is refused.
     */
    @Test fun randomPlatesAgreeWithBruteForce() {
        val r = Random(20261214)
        var accepted = 0; var refused = 0
        repeat(1500) {
            val plate = randomPlate(r)
            val problems = SequentialPlate.check(plate, x1)
            if (problems.isEmpty()) { accepted++; assertTrue(!Plates.collides(plate, x1, shrink = SequentialPlate.SLACK), "accepted but collides: $plate") }
            else refused++
            if (Plates.collides(plate, x1, shrink = SequentialPlate.SLACK + 0.5)) assertTrue(problems.isNotEmpty(), "collides but accepted: $plate")
        }
        assertTrue(accepted > 150 && refused > 150, "accepted $accepted, refused $refused")
    }
}

/** A random plate of 2 to 5 convex objects, heights round the X1's limits. */
internal fun randomPlate(r: Random): List<Footprint> {
    val n = 2 + r.nextInt(4)
    val heights = listOf(2.0, 4.1, 4.3, 10.0, 33.9, 34.1, 60.0, 89.9, 90.5, 150.0)
    return List(n) { i ->
        val cx = r.nextDouble(15.0, 241.0); val cy = r.nextDouble(15.0, 241.0); val s = r.nextDouble(3.0, 14.0)
        val pts = List(3 + r.nextInt(6)) { P2(cx + r.nextDouble(-s, s), cy + r.nextDouble(-s, s)) }
        val h = if (r.nextInt(3) == 0) heights[r.nextInt(heights.size)] else r.nextDouble(1.0, 120.0)
        Footprint("o$i", Planar.hull(pts), h)
    }.filter { it.hull.size >= 3 }.let { if (it.size >= 2) it else randomPlate(r) }
}
