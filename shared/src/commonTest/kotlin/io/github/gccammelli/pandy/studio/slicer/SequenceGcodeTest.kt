// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.model.Planar
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SequenceGcodeTest {
    private val x1 = Plates.X1
    private val far = x1.radius + 1
    private fun problems(g: String) = SequenceGcode.problems(g)

    @Test fun readsTheConfigBlock() {
        val s = SequenceGcode.settings(Plates.HEADER)
        assertEquals(x1, s.clearance); assertEquals("by object", s.sequence)
        assertEquals(256.0, s.maxX); assertEquals(0.0, s.minY)
        // Without a config block every "; key = value" line counts; without a printable area the whole plane does.
        val bare = SequenceGcode.settings("; printer_model = Bambu Lab A1 mini\nG1 X1\n")
        assertEquals(Clearance.KNOWN["Bambu Lab A1 mini"], bare.clearance); assertEquals(null, bare.sequence); assertTrue(bare.maxX > 1e8)
        // A blank printer_model: the inherited system printer names it.
        assertEquals("Bambu Lab X1 Carbon", SequenceGcode.printerModel(mapOf("printer_model" to "", "inherits_group" to "\"0.20mm Standard @BBL X1C\";\"Bambu PLA Basic @BBL X1C\";\"Bambu Lab X1 Carbon 0.4 nozzle\"")))
        assertEquals(null, SequenceGcode.printerModel(mapOf("inherits_group" to "\"My printer 0.4 nozzle\"")))
        assertEquals(null, SequenceGcode.printerModel(emptyMap()))
        assertEquals("Bambu Lab P1S", SequenceGcode.printerModel(mapOf("printer_model" to "\"Bambu Lab P1S\"")))
    }

    @Test fun printingByObjectFarEnoughApartPasses() {
        val plate = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 20.0), Plates.box("b", 30.0 + far, 20.0, 10.0, 10.0, 60.0))
        assertEquals(emptyList(), problems(Plates.slice(plate)))
    }

    @Test fun printingByLayerPasses() {
        // Two objects 5 mm apart, layer by layer: nothing printed is ever above the nozzle.
        val a = Plates.box("a", 20.0, 20.0, 10.0, 10.0, 6.0); val b = Plates.box("b", 35.0, 20.0, 10.0, 10.0, 12.0)
        val g = StringBuilder(Plates.HEADER)
        var z = 0.2
        while (z <= 12.0) {
            g.append("; CHANGE_LAYER\nG1 Z$z\n")
            for ((i, o) in listOf(a, b).withIndex()) if (z <= o.height) {
                g.append("; start printing object, unique label id: $i\nG1 X${o.hull[0].x} Y${o.hull[0].y}\n")
                for (p in o.hull.drop(1) + o.hull[0]) g.append("G1 X${p.x} Y${p.y} E0.4\n")
                g.append("G1 Z${z + 0.4}\n; stop printing object, unique label id: $i\nG1 Z$z\n")
            }
            z += 1.0
        }
        assertEquals(emptyList(), problems(g.toString()))
    }

    @Test fun objectsTooCloseAreRefused() {
        val plate = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 20.0), Plates.box("b", 30.0 + 40.0, 20.0, 10.0, 10.0, 10.0))
        val p = problems(Plates.slice(plate))
        assertTrue(p.isNotEmpty() && p.first().contains("the toolhead, 68 mm round the nozzle") && p.first().contains("1st object printed, which is 20 mm tall"), "$p")
    }

    @Test fun withinTheAllowanceAndJustOutsideIt() {
        for ((gap, ok) in listOf(x1.radius - SequenceGcode.SLACK + 0.01 to true, x1.radius - SequenceGcode.SLACK - 0.01 to false)) {
            val plate = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 20.0), Plates.box("b", 30.0 + gap, 20.0, 10.0, 10.0, 10.0))
            assertEquals(ok, problems(Plates.slice(plate)).isEmpty(), "gap $gap")
        }
    }

    @Test fun nozzleBesideLowObjects() {
        // Both lower than the nozzle: only its own width counts.
        val plate = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 3.0), Plates.box("b", 30.0 + 5.0, 20.0, 10.0, 10.0, 3.0))
        assertEquals(emptyList(), problems(Plates.slice(plate)))
        val touching = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 3.0), Plates.box("b", 30.0 + 2.0, 20.0, 10.0, 10.0, 3.0))
        assertTrue(problems(Plates.slice(touching)).single().contains("the nozzle, at Z 0.2 mm, comes within 2 mm"))
        // Just above the nozzle tip the nozzle is narrower: 0.4 mm of print beside it, 1.2 mm away, is fine.
        val low = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 0.6), Plates.box("b", 31.2, 20.0, 10.0, 10.0, 0.6))
        assertEquals(emptyList(), problems(Plates.slice(low, layer = 0.4)))
    }

    @Test fun theRodOverAnEarlierObject() {
        // Taller than the rod, level in Y with what prints next, though far enough apart for the toolhead.
        val plate = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, x1.heightToRod + 5), Plates.box("b", 30.0 + far, 20.0, 10.0, 10.0, 5.0))
        assertTrue(problems(Plates.slice(plate)).single().contains("gantry rod"))
        // Apart in Y by more than the rod's reach: fine up to the top of the toolhead.
        val apart = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, x1.heightToLid - 1), Plates.box("b", 30.0 + far, 30.0 + far, 10.0, 10.0, 5.0))
        assertEquals(emptyList(), problems(Plates.slice(apart, layer = 2.0)))
        val over = listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, x1.heightToLid + 1), Plates.box("b", 30.0 + far, 30.0 + far, 10.0, 10.0, 5.0))
        assertTrue(problems(Plates.slice(over, layer = 2.0)).any { it.contains("is lower than the 1st object printed") })
    }

    @Test fun travellingLowBetweenObjects() {
        // Three objects: the tall one first, then a short one; travelling on from the short one at its own height
        // instead of the tallest's crosses the tall one.
        val tall = Plates.box("tall", 120.0, 20.0, 10.0, 10.0, 30.0)
        val short = Plates.box("short", 120.0 - far - 10, 120.0, 10.0, 10.0, 5.0)
        val last = Plates.box("last", 120.0 + far + 10, 20.0 + 0.0, 10.0, 10.0, 5.0)
        val plate = listOf(tall, short, last)
        assertEquals(emptyList(), SequentialPlate.check(plate, x1))
        val sane = problems(Plates.slice(plate))
        assertTrue(sane.none { "toolhead" in it || "nozzle" in it }, "$sane")
        val buggy = problems(Plates.slice(plate) { _, previous -> previous.height + 0.4 })
        assertTrue(buggy.any { "the toolhead" in it && "1st object printed, which is 30 mm tall" in it }, "$buggy")
    }

    @Test fun relativeMovesArcsAndResets() {
        val start = Plates.HEADER + "; start printing object, unique label id: 1\nG1 Z0.2\nG1 X20 Y20\n"
        // A 20 mm tall column at (20, 20), then the head comes down beside it in relative moves.
        val column = (1..100).joinToString("") { "G1 Z${it * 0.2}\nG1 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" } + "; stop printing object, unique label id: 1\n"
        val down = "G91\nG1 X60\nG1 Z-19\nG90\n"
        assertTrue(problems(start + column + down).any { "toolhead" in it })
        // The same with an arc swinging past the column.
        val arc = "G1 Z25\nG1 X100 Y20\nG1 Z1\nG3 X100 Y20 I-40 J0\n"
        assertTrue(problems(start + column + arc).any { "toolhead" in it })
        // G92 sets the position without moving: no move, no problem.
        // G92 moving the coordinates once something is printed: Pandy cannot follow the print, so it is refused.
        assertTrue(problems(start + column + "G1 Z25\nG92 Z0\nM104 S0\n").single().contains("G92 moves the coordinates"))
        assertEquals(emptyList(), problems(start + column + "G1 Z25\nG92 E0\nM104 S0\n"))
        // Extruding in absolute E counts only when E grows; the column's material is there either way.
        assertTrue(problems(start + "M82\nG92 E0\n" + (1..100).joinToString("") { "G1 Z${it * 0.2}\nG1 X20.5 Y20 E${it * 2}\nG1 X20 Y20 E${it * 2 + 1}\n" } +
            "G1 E0\n; stop printing object, unique label id: 1\n" + down).any { "toolhead" in it })
    }

    @Test fun commandsThatMoveOnTheirOwn() {
        val base = Plates.slice(listOf(Plates.box("a", 20.0, 20.0, 10.0, 10.0, 20.0), Plates.box("b", 30.0 + far, 20.0, 10.0, 10.0, 10.0)))
        // Inserted while the second object's first layer prints, below the first object's top.
        val at = base.indexOf("E0.5\n", base.indexOf("unique label id: 11")) + 5
        fun with(cmd: String) = problems(base.substring(0, at) + cmd + "\n" + base.substring(at))
        assertTrue(with("G28").first().contains("G28 drives the nozzle down to the bed after 20 mm"))
        assertTrue(with("G29 A").first().contains("G29"))
        assertTrue(with("G380 S3 Z-5").first().contains("G380"))
        assertTrue(with("T1").first().contains("T1 may move the toolhead"))
        assertTrue(with("M620.1 X10 Y20 F21000 P0").first().contains("M620.1"))
        assertTrue(with("M976 S1 P1").first().contains("first-layer scan"))
        assertTrue(with("M1234 S1").first().contains("M1234 may move the toolhead"))
        assertTrue(with("G28 X").first().contains("G28 may move the toolhead"))
        assertTrue(with("G2 X100 Y100 R30").first().contains("G2"))
        // Known to stay put.
        for (cmd in listOf("M400", "M106 P2 S255", "M104 S220", "M620.1 E F523 T240", "M1002 judge_flag timelapse_record_flag", "M622 J1", "G4 P100", "M971 S11 C10 O0", "G92 E0", "M73 P50 R10"))
            assertEquals(emptyList(), with(cmd), cmd)
    }

    @Test fun whatPandyCannotFollowIsRefused() {
        val start = Plates.HEADER + "; start printing object, unique label id: 1\nG1 Z0.2\nG1 X20 Y20\n"
        val column = (1..100).joinToString("") { "G1 Z${it * 0.2}\nG1 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" } + "; stop printing object, unique label id: 1\n"
        assertTrue(problems(start + column + "G20\n").single().contains("inches"))
        assertTrue(problems(start + column + "G18\nG2 X40 Z5 I10 K0\n").any { "outside the XY plane" in it })
        assertEquals(emptyList(), problems(start + column + "G18\nG17\nG1 Z21\nG2 X40 Y20 I10 J0\n"))
        // After an unknown command (above the print, so it is fine itself) the head could be anywhere: coming down
        // below the print's top before X, Y and Z are named again is refused; going on above it is not.
        val above = start + column + "G1 Z25\nM9999\n"
        assertEquals(emptyList(), problems(above + "G1 Z26\nG1 X200 Y200 Z30\n"))
        assertTrue(problems(above + "G1 X100\nG1 Z1\n").single().contains("the head's position is not known reaches Z 1 mm"))
        // Once known again, moves are followed as before.
        assertTrue(problems(above + "G1 X100 Y100 Z25\nG1 X60 Y20 Z1\n").single().contains("the toolhead"))
    }

    @Test fun theStartSequenceIsThePrinterMakers() {
        // Purge lines and homing before the first layer, a low purge line touched by the first layer, and a purge
        // in front of the plate: none of it is the print's.
        val g = Plates.HEADER.replace("G1 X200 E10\n", "G1 X200 E10\nG1 Y-0.5 Z5.8\nG1 X250 E10\nG28\nG1 X100 Y100 Z0.2\n") +
            "; CHANGE_LAYER\n; start printing object, unique label id: 1\nG1 Z0.2\nG1 X128 Y0.5 E1\nG1 X140 Y0.5 E1\n; stop printing object, unique label id: 1\n"
        assertEquals(emptyList(), problems(g))
        // But homing once the print has grown is not.
        val grown = g + (1..30).joinToString("") { "G1 Z${it * 0.2}\nG1 X128 Y20 E1\n" } + "G28\n"
        assertTrue(problems(grown).single().contains("G28 drives the nozzle down to the bed after 6 mm"))
    }

    @Test fun unlabelledPrintsAreOneObject() {
        // A file without object labels: everything printed counts as one, so a toolhead coming down beside an
        // earlier part of it is still caught.
        val g = Plates.HEADER + "; CHANGE_LAYER\n" + (1..100).joinToString("") { "G1 Z${it * 0.2}\nG1 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" } +
            "G1 Z25\nG1 X80 Y20\nG1 Z0.2\nG1 X81 Y20 E1\n"
        assertTrue(problems(g).single().contains("material outside any object"))
    }

    @Test fun filesWithoutStartMarkersAreCheckedFromTheTop() {
        // No labels and no layer markers: everything counts, the start sequence too.
        val g = "G28\nG90\nM83\nG1 Z0.2 F600\nG1 X20 Y20\n" + (1..100).joinToString("") { "G1 Z${it * 0.2}\nG01 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" } +
            "G1 Z25\nG00 X80 Y20\nG1 Z0.2\n"
        assertTrue(problems(g).single().contains("the toolhead"), "${problems(g)}")
        // OrcaSlicer's layer marker ends the start sequence as Bambu Studio's does.
        assertTrue(problems("G1 X0 Y0 Z5\nM83\n;LAYER_CHANGE\n" + g.substringAfter("G1 X20 Y20\n")).single().contains("the toolhead"))
    }

    @Test fun atMostFiveProblems() {
        val plate = (0 until 8).map { Plates.box("o$it", 10.0 + it * 30.0, 20.0, 10.0, 10.0, 10.0 + it) }
        val p = problems(Plates.slice(plate))
        assertEquals(SequenceGcode.MAX_PROBLEMS, p.size)
        assertEquals(p.size, p.distinct().size)
        assertTrue(p.all { it.startsWith("Line ") })
    }

    @Test fun manySmallObjects() {
        val plate = (0 until 13).map { Plates.box("o$it", 10.0 + (it % 4) * 60.0, 10.0 + (it / 4) * 60.0, 5.0, 5.0, 2.0) }
        // Lower than the nozzle and 55 mm apart: fine, whatever the count.
        assertEquals(emptyList(), problems(Plates.slice(plate, layer = 0.5)))
    }

    /**
     * Random plates sliced by object: whatever the plate check lets through, the G-code check passes; and whenever
     * the brute-force search finds a collision beyond the G-code check's allowance, the G-code check finds one too.
     */
    @Test fun randomPlatesSlicedByObject() {
        val r = Random(4242)
        var passed = 0; var caught = 0
        repeat(250) {
            val plate = randomPlate(r).map { it.copy(height = minOf(it.height, 60.0)) }
            val g = Plates.slice(plate, layer = 2.0)
            val p = problems(g)
            if (SequentialPlate.check(plate, x1).isEmpty()) { passed++; assertEquals(emptyList(), p, "$plate") }
            if (Plates.collides(plate, x1, shrink = SequenceGcode.SLACK + 0.05, layer = 2.0)) { caught++; assertTrue(p.isNotEmpty(), "missed: $plate") }
        }
        assertTrue(passed > 20 && caught > 50, "passed $passed, caught $caught")
    }

    /** Random travel heights between objects: too low over a taller, earlier object is caught. */
    @Test fun randomTravelHeights() {
        val r = Random(99)
        var caught = 0
        repeat(150) {
            val plate = randomPlate(r).map { it.copy(height = minOf(it.height, 30.0)) }
            if (SequentialPlate.check(plate, x1).isNotEmpty()) return@repeat
            val lift = r.nextDouble(0.0, 35.0)
            val g = Plates.slice(plate, layer = 2.0) { _, _ -> lift }
            val p = problems(g)
            // Travelling from object k to k+1 at [lift], straight across: does it pass within reach of a taller one?
            var hits = false
            for (k in 0 until plate.size - 1) {
                val from = plate[k].hull.let { h -> io.github.gccammelli.pandy.studio.model.P2(h.sumOf { it.x } / h.size, h.sumOf { it.y } / h.size) }
                val to = plate[k + 1].hull.let { h -> io.github.gccammelli.pandy.studio.model.P2(h.sumOf { it.x } / h.size, h.sumOf { it.y } / h.size) }
                for (j in 0..k) {
                    val d = Planar.segmentHull(from, to, plate[j].hull)
                    val h = plate[j].height
                    if ((h > lift + x1.nozzleHeight && d < x1.radius - SequenceGcode.SLACK - 0.05) || (h > lift + 1.75 && d < Clearance.NOZZLE_RADIUS - 0.55)) hits = true
                }
            }
            if (hits) { caught++; assertTrue(p.isNotEmpty(), "missed at lift $lift: $plate") }
            if (lift >= plate.maxOf { it.height } + 0.05) assertEquals(emptyList(), p, "lift $lift over ${plate.maxOf { it.height }}")
        }
        assertTrue(caught > 10, "caught $caught")
    }
}
