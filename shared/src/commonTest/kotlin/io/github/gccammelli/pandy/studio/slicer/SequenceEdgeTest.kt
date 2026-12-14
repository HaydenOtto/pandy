// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.model.P2
import io.github.gccammelli.pandy.studio.model.Planar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The corners of the by-object checks: odd settings, odd G-code, and every message. */
class SequenceEdgeTest {
    private val x1 = Plates.X1
    private fun problems(g: String) = SequenceGcode.problems(g)
    private fun List<String>.one(): String { assertEquals(1, size, toString()); return first() }
    private val column = Plates.HEADER + "; start printing object, unique label id: 1\nG1 Z0.2\nG1 X20 Y20\n" +
        (1..100).joinToString("") { "G1 Z${it * 0.2}\nG1 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" } + "; stop printing object, unique label id: 1\n"

    @Test fun oddPrintableAreasMeanThePlaneIsThePlate() {
        for (area in listOf("0x0,256x0", "0x0,abc,256x256", "0x0,1x2x3,4x4", "", "a,b,c", "NaNx0,256x0,256x256,0x256", "0x0,Infinityx0,256x256,0x256", "0x0,256x0,256x256,0x256,oops")) {
            val s = SequenceGcode.settings("; CONFIG_BLOCK_START\n; printable_area = $area\n; CONFIG_BLOCK_END")
            assertTrue(s.maxX > 1e8 && s.minY < -1e8, area)
        }
        // The config block's last line may end the file.
        assertEquals("by layer", SequenceGcode.settings("; CONFIG_BLOCK_START\n; print_sequence = by layer").sequence)
        assertEquals("by layer", SequenceGcode.config("; print_sequence = by layer\n;notakey = 1\n; = x\n; key without value\n")["print_sequence"])
        assertEquals("1", SequenceGcode.config("; a = 1\n; a = 2\n")["a"]) // the first wins
        assertEquals(null, SequenceGcode.printerModel(mapOf("printer_model" to "  ", "inherits_group" to "")))
        assertEquals(null, SequenceGcode.printerModel(mapOf("inherits_group" to "\"x\";\"Unknown Printer 0.4 nozzle\"")))
    }

    @Test fun manyPointsInOneLayerAreKeptAsTheirOutline() {
        // 10 000 extrusions at one height round a 10 mm circle: the outline still keeps the toolhead away.
        val ring = (0 until 10_000).joinToString("") { i ->
            val a = i * 2 * kotlin.math.PI / 997
            "G1 X${100 + 5 * kotlin.math.cos(a)} Y${100 + 5 * kotlin.math.sin(a)} E0.01\n"
        }
        val g = Plates.HEADER + "; start printing object, unique label id: 1\nG1 X100 Y100 Z10\n" + ring + "; stop printing object, unique label id: 1\n"
        assertEquals(emptyList(), problems(g + "G1 Z10.5\nG1 X200 Y100\nG1 Z0.2\n"))
        assertTrue(problems(g + "G1 Z10.5\nG1 X150 Y100\nG1 Z0.2\n").one().contains("comes within 45 mm"))
    }

    @Test fun aTallPurgeLineCounts() {
        // The start sequence laying something taller than a purge line on the plate: it is named as the purge line.
        val g = Plates.HEADER + "G1 X50 Y50 Z0.2\n" + (1..30).joinToString("") { "G1 Z${it * 0.2}\nG1 X51 Y50 E0.5\nG1 X50 Y50 E0.5\n" } +
            "G1 Z7\nG1 X60 Y60\n; CHANGE_LAYER\nG1 Z0.2\nG1 X61 Y60 E1\n"
        assertTrue(problems(g).one().contains("the purge line, which is 6 mm tall"))
    }

    @Test fun positionsAndHoming() {
        // G92 moves nothing but changes where the head is said to be.
        // A coordinate reset with print on the plate is refused: the same descent written without G92 is too.
        val reset = problems(column + "G1 Z25\nG92 Z100\nG1 Z76\n")
        assertTrue(reset.any { "G92 moves the coordinates" in it }, "$reset")
        assertTrue(problems(column + "G1 Z25\nG1 Z1\n").isNotEmpty())
        // Before anything is printed (the start sequence), G92 is the printer maker's.
        assertEquals(emptyList(), problems(Plates.HEADER + "G92 X0 Y0 Z0\n; CHANGE_LAYER\nG1 X100 Y100 Z0.2\nG1 X101 Y100 E1\n"))
        // Homing X or Y alone at a safe height is fine; afterwards that axis is unknown until named again.
        assertEquals(emptyList(), problems(column + "G1 Z25\nG28 X\nG1 Y200\nG1 X200 Z30\n"))
        assertEquals(emptyList(), problems(column + "G1 Z25\nG28 Y\nG1 X200 Y200 Z30\n"))
        assertTrue(problems(column + "G1 Z25\nG28 Y\nG1 Z5\n").one().contains("position is not known"))
        // Homing Z (with X) drives the nozzle down.
        assertTrue(problems(column + "G1 Z25\nG28 X Z\n").one().contains("G28 drives the nozzle down"))
    }

    @Test fun commandWords() {
        val at = column + "G1 Z21\nG1 X200 Y200\nG1 Z10\n" // far from the column, below its top
        // "T" alone and "Tx" are no tool changes; "M620.1 E" moves nothing; "G0" and "G00" are the same.
        assertTrue(problems(at + "T\n").one().contains("T may move")) // unknown word
        assertTrue(problems(at + "M620.1 E F300\n").isEmpty())
        assertTrue(problems(at + "M620.1 Y100\n").one().contains("M620.1"))
        assertEquals(problems(column + "G1 Z25\nG0 X60 Y20 Z1\n"), problems(column + "G1 Z25\nG00 X60 Y20 Z1\n"))
        assertEquals(problems(column + "G1 Z25\nG1 X60 Y20 Z1\n"), problems(column + "G1 Z25\nG01 X60 Y20 Z1\n"))
        // Lowercase and tabs.
        assertTrue(problems(column + "g1\tz25\ng1 x60 y20\ng1\tz1\n").one().contains("the toolhead"))
        // Numbers that are not numbers are ignored; a word without a number is a flag.
        assertEquals(emptyList(), problems(column + "G1 Zabc\nM1002 judge_flag x\n"))
        assertEquals(emptyList(), problems(column + "G1 Z25 Xnan\n"))
        // Comment-only and blank lines.
        assertEquals(emptyList(), problems(column + "\n   \n; just a comment\n"))
        // A G2 with a radius is not followed: refused below the print.
        assertTrue(problems(at + "G2 X30 Y30 R5\n").any { "G2 may move" in it })
        assertTrue(problems(at + "G3 X30 Y30 R5\n").any { "G3 may move" in it })
    }

    @Test fun arcsWithTurnsAndBothDirections() {
        // A clockwise helix round the column's top at a safe height, then counter-clockwise twice.
        assertEquals(emptyList(), problems(column + "G1 Z21\nG1 X22 Y20\nG17\nG2 Z22 I-2 J0 P1\nG3 X22 Y20 I-2 J0 P2\n"))
        // The same circle at a lower height grazes the column.
        assertTrue(problems(column + "G1 Z21\nG1 X24 Y20\nG1 Z1\nG2 X24 Y20 I-2 J0\n").isNotEmpty())
    }

    @Test fun theRodSeesWhereTheWholeMoveGoes() {
        // A move along X far from the column but across its Y, low enough for the rod to reach the column.
        val tall = Plates.HEADER + "; start printing object, unique label id: 1\nG1 Z0.2\nG1 X20 Y20\n" +
            (1..200).joinToString("") { "G1 Z${it * 0.2}\nG1 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" } + "; stop printing object, unique label id: 1\n"
        assertTrue(problems(tall + "G1 Z45\nG1 X200 Y20\nG1 Z1\n").one().contains("gantry rod"))
        assertEquals(emptyList(), problems(tall + "G1 Z45\nG1 X200 Y200\nG1 Z1\nG1 X220 Y210\n"))
        // Diagonal: starts level with the column in Y, ends far from it.
        assertTrue(problems(tall + "G1 Z45\nG1 X200 Y30\nG1 Z1\nG1 X220 Y200\n").one().contains("gantry rod"))
    }

    @Test fun ordinalsInMessages() {
        assertEquals(listOf("1st", "2nd", "3rd", "4th", "11th", "12th", "13th", "21st", "22nd", "23rd", "101st", "111th"),
            listOf(1, 2, 3, 4, 11, 12, 13, 21, 22, 23, 101, 111).map { SequenceGcode.ordinal(it) })
        // Two columns: coming down beside the second names it.
        fun col(i: Int, x: Int) = "; start printing object, unique label id: $i\nG1 Z0.2\nG1 X$x Y20\n" +
            (1..30).joinToString("") { "G1 Z${it * 0.2}\nG1 X${x}.5 Y20 E0.1\n" } + "; stop printing object, unique label id: $i\nG1 Z7\n"
        val g = Plates.HEADER + col(1, 20) + "G1 X200 Y200\n" + col(2, 200) + "G1 X170 Y20\nG1 Z1\n"
        assertTrue(SequenceGcode.problems(g).any { "the 2nd object printed" in it }, "${SequenceGcode.problems(g)}")
    }

    @Test fun clearanceValuesAsFilesWriteThem() {
        // "68" or "68,68" (one per extruder); semicolons too.
        assertEquals(80.0, Clearance.of("Bambu Lab X1 Carbon", mapOf("extruder_clearance_max_radius" to "80,70")::get).radius)
        assertEquals(80.0, Clearance.of("Bambu Lab X1 Carbon", mapOf("extruder_clearance_max_radius" to "80;70")::get).radius)
        assertEquals(68.0, Clearance.of("Bambu Lab X1 Carbon", mapOf("extruder_clearance_max_radius" to "inf")::get).radius)
        assertEquals(x1, Clearance.of("  Bambu Lab X1 Carbon  ") { null })
    }

    @Test fun platesWithEmptyOutlines() {
        // An object without an outline (an empty mesh) is skipped, wherever it is in the order.
        val empty = Footprint("empty", emptyList(), 50.0)
        val a = Plates.box("a", 0.0, 0.0, 10.0, 10.0, 50.0); val b = Plates.box("b", 100.0, 0.0, 10.0, 10.0, 5.0)
        assertEquals(1, SequentialPlate.check(listOf(a, b), x1).size)
        assertEquals(1, SequentialPlate.check(listOf(a, empty, b), x1).size)
        assertEquals(emptyList(), SequentialPlate.check(listOf(empty, b), x1))
        assertEquals(emptyList(), SequentialPlate.check(listOf(b, empty), x1))
        assertEquals(emptyList(), SequentialPlate.check(listOf(a.copy(height = 30.0), empty), x1))
    }

    @Test fun skirtAndBrimFromOddSettings() {
        assertEquals(0.0, SequentialPlate.brimReach(mapOf("brim_type" to "")::get))
        assertEquals(5.0, SequentialPlate.brimReach(mapOf("brim_type" to "outer_only", "brim_width" to "5", "brim_object_gap" to "x")::get))
        assertEquals(0.0, SequentialPlate.brimReach(mapOf("brim_type" to "outer_only", "brim_width" to "-3")::get))
        val skirt = mapOf("skirt_per_object" to "1", "skirt_loops" to "1", "skirt_height" to "1")
        // No distance, nozzle or widths given: 0 mm away, a 0.4 mm nozzle's default width.
        val w = 0.4 * 1.125
        assertTrue(kotlin.math.abs(SequentialPlate.skirtReach(skirt::get) - (0.5 * (w - 0.2 * (1 - kotlin.math.PI / 4)) + 0.5 * w)) < 1e-9)
        // A line width as a share of the nozzle and a bad first-layer width falling back to it.
        val r = SequentialPlate.skirtReach((skirt + ("initial_layer_line_width" to "bad%") + ("line_width" to "100%"))::get)
        assertTrue(kotlin.math.abs(r - (0.5 * (0.4 - 0.2 * (1 - kotlin.math.PI / 4)) + 0.2)) < 1e-9)
        assertEquals(0.0, SequentialPlate.skirtReach((skirt + ("skirt_loops" to "x"))::get))
        assertEquals(0.0, SequentialPlate.skirtReach((skirt + ("draft_shield" to "0") + ("skirt_loops" to "0"))::get))
        assertTrue(SequentialPlate.skirtReach((skirt + ("draft_shield" to "enabled") + ("skirt_height" to "0"))::get) > 0)
        assertEquals(0.0, SequentialPlate.skirtReach((skirt - "skirt_per_object")::get))
    }

    @Test fun windowsLineEnds() {
        val crlf = column.replace("\n", "\r\n") + "G1 Z25\r\nG1 X60 Y20\r\nG1 Z1\r\n"
        assertTrue(problems(crlf).one().contains("the toolhead"))
        assertEquals(emptyList(), problems(column.replace("\n", "\r\n")))
    }

    @Test fun arcsLayMaterialToo() {
        // A 15 mm tall ring printed with arcs round (100, 100), radius 10: its outline is the circle, not its ends.
        val ring = Plates.HEADER + "; start printing object, unique label id: 1\nG1 X110 Y100 Z0.2\n" +
            (1..75).joinToString("") { "G1 Z${it * 0.2}\nG3 X110 Y100 I-10 J0 E2\n" } + "; stop printing object, unique label id: 1\n"
        // 2 mm beside the circle's far side (x = 88): within the nozzle's reach only if the arc was followed.
        problems(ring + "G1 Z16\nG1 X88 Y100\nG1 Z1\n").let { p -> assertTrue(p.any { "the nozzle, at Z" in it }, "$p") }
        // Radius arcs: G2 from (110, 100) to (90, 100) with R10 is the lower half circle, through (100, 90).
        val half = Plates.HEADER + "; start printing object, unique label id: 1\nG1 X110 Y100 Z0.2\n" +
            (1..75).joinToString("") { "G1 Z${it * 0.2}\nG1 X110 Y100\nG2 X90 Y100 R10 E2\n" } + "; stop printing object, unique label id: 1\n"
        problems(half + "G1 Z16\nG1 X100 Y88\nG1 Z1\n").let { p -> assertTrue(p.any { "the nozzle, at Z" in it }, "$p") }
        problems(half + "G1 Z16\nG1 X100 Y112\nG1 Z1\n").let { p -> assertTrue(p.none { "the nozzle, at Z" in it }, "$p") }
        // R negative: the long way round (from (110, 100) clockwise to (100, 110), through (100, 90)).
        val long = Plates.HEADER + "; start printing object, unique label id: 1\nG1 X110 Y100 Z0.2\n" +
            (1..75).joinToString("") { "G1 Z${it * 0.2}\nG1 X110 Y100\nG2 X100 Y110 R-10 E2\n" } + "; stop printing object, unique label id: 1\n"
        problems(long + "G1 Z16\nG1 X100 Y88\nG1 Z1\n").let { p -> assertTrue(p.any { "the nozzle, at Z" in it }, "$p") }
    }

    @Test fun toolChangesAsBambuStudioWritesThem() {
        // By object with an AMS: between objects Bambu Studio lifts to the tallest printed so far plus 3 mm, then
        // changes filament. Done so, it passes; changing at the next object's first layer does not.
        val first = Plates.HEADER + "; start printing object, unique label id: 1\nG1 Z0.2\nG1 X20 Y20\n" +
            (1..100).joinToString("") { "G1 Z${it * 0.2}\nG1 X20.5 Y20 E0.1\nG1 X20 Y20 E0.1\n" } + "; stop printing object, unique label id: 1\n"
        val change = "M620 S1A\nM204 S9000\nG1 Z23 F1200\nG1 X70 F21000\nG1 Y245\nG1 Y265 F3000\nM400\nM620.1 E F523 T240\nT1\nM620.1 E F523 T240\n" +
            "G1 E10\nG1 X165 F15000\nG1 Y256\nG1 Z23 F3000\nM621 S1A\n"
        val second = "G1 X120 Y20\n; start printing object, unique label id: 2\nG1 Z0.2\nG1 X121 Y20 E1\n; stop printing object, unique label id: 2\n"
        assertEquals(emptyList(), problems(first + change + second))
        assertTrue(problems(first + second.replace("G1 Z0.2\n", "G1 Z0.2\nT1\n")).first().contains("T1 may move the toolhead"))
    }

    @Test fun aLargeFileIsQuick() {
        // 400 layers of four 30-sided objects printed by object, 2 mm apart in Y from nothing: about 50 000 moves.
        val objs = (0 until 4).map { k ->
            val cx = 30.0 + k * 70; val cy = 128.0
            Footprint("o$k", Planar.hull((0 until 30).map { P2(cx + 10 * kotlin.math.cos(it * 0.2094), cy + 10 * kotlin.math.sin(it * 0.2094)) }), 40.0 + k)
        }
        val g = Plates.slice(objs, layer = 0.4)
        val t0 = kotlin.time.TimeSource.Monotonic.markNow()
        val p = problems(g)
        val took = t0.elapsedNow()
        // 70 mm apart centre to centre is 50 mm between them, and they are level in Y: each later one is too close.
        assertEquals(SequenceGcode.MAX_PROBLEMS, p.size, "$p")
        assertTrue(took.inWholeSeconds < 10, "took $took for ${g.length / 1000} kB")
    }

    @Test fun blocksThePrinterMaySkip() {
        // M622 J… … M623: the time-lapse block moves to the chute and back, or the printer skips it. Afterwards the
        // head may be where the block left it or where it was, so coming down before X, Y and Z are named is refused.
        val g = column + "G1 Z25\nG1 X200 Y200\nM622 J1\nG1 Z26\nG1 X65 Y245\nG1 Y265\nM623\n"
        assertTrue(problems(g + "G1 Z1\n").one().contains("position is not known"))
        assertEquals(emptyList(), problems(g + "G1 X200 Y200 Z25\nG1 Z1\n"))
        // A block that moves nothing changes nothing; nor does one before the print.
        assertEquals(emptyList(), problems(column + "G1 Z25\nG1 X200 Y200\nM622 J1\nM971 S11 C10 O0\nM623\nG1 Z1\n"))
        // Nested blocks end together; a stray M623 does nothing.
        assertTrue(problems(column + "G1 Z25\nG1 X200 Y200\nM622 J1\nM622 J0\nG1 X210\nM623\nM623\nM623\nG1 Z1\n").one().contains("position is not known"))
    }

    @Test fun lineNumbersAndChecksums() {
        // "N12 G1 X60*34": the line number and checksum go, the move is followed.
        val g = column + "N10 G1 Z25*11\nN11 G1 X60 Y20*90\nN12 G1 Z1*3\n"
        assertTrue(problems(g).one().contains("the toolhead"))
        assertEquals(emptyList(), problems(column + "N10 G1 Z25*11\nN11 G1 X200 Y200*90\nN12 G1 Z1*3\nN13\n"))
    }

    @Test fun commandsThatMoveTheHeadLoseItsPlace() {
        // After a tool change the head's X and Y are not known: coming down before they are named is refused.
        assertTrue(problems(column + "G1 Z25\nG1 X200 Y200\nT1\nG1 Z1\n").one().contains("position is not known"))
        assertEquals(emptyList(), problems(column + "G1 Z25\nG1 X200 Y200\nT1\nG1 X200 Y200\nG1 Z1\n"))
        // An arc in another plane, even below a purge line's height, is not followed.
        assertTrue(problems(Plates.HEADER + "; CHANGE_LAYER\nG1 X50 Y50 Z0.2\nG1 X51 Y50 E1\nG18\nG2 X60 Z0.2 I5 K0\n").any { "XY plane" in it })
    }

    @Test fun orcasReachKeyCounts() {
        // OrcaSlicer writes the reach as extruder_clearance_radius: a wider one than the table's is kept.
        assertEquals(90.0, Clearance.of("Bambu Lab X1 Carbon", mapOf("extruder_clearance_radius" to "90")::get).radius)
        assertEquals(68.0, Clearance.of("Bambu Lab X1 Carbon", mapOf("extruder_clearance_radius" to "57", "extruder_clearance_max_radius" to "68")::get).radius)
        assertEquals(80.0, Clearance.of("Bambu Lab X1 Carbon", mapOf("extruder_clearance_radius" to "57", "extruder_clearance_max_radius" to "80")::get).radius)
    }

    @Test fun theLaterObjectsBrimIsUnderTheRodToo() {
        // A 40 mm object, then a 10 mm one 34.1 mm behind it in Y: clear of the rod by the model, not with a 5 mm brim.
        val tall = Plates.box("tall", 20.0, 20.0, 10.0, 10.0, 40.0); val later = Plates.box("later", 150.0, 64.1, 10.0, 10.0, 10.0)
        assertEquals(emptyList(), SequentialPlate.check(listOf(tall, later), x1))
        assertTrue(SequentialPlate.check(listOf(tall, later), x1, brim = 5.0).single().message(listOf("tall", "later")).contains("gantry rod"))
        assertTrue(SequentialPlate.check(listOf(tall, later), x1, skirt = 5.0).any { it is SequenceProblem.TooTall })
    }

    @Test fun orcasSkirtType() {
        val skirt = mapOf("skirt_loops" to "1", "skirt_height" to "1", "skirt_distance" to "2")
        assertTrue(SequentialPlate.skirtReach((skirt + ("skirt_type" to "perobject"))::get) > 2)
        assertEquals(0.0, SequentialPlate.skirtReach((skirt + ("skirt_type" to "combined") + ("skirt_per_object" to "1"))::get))
        assertTrue(SequentialPlate.skirtReach((skirt + ("skirt_per_object" to "1"))::get) > 2)
    }

    @Test fun oddWords() {
        val high = column + "G1 Z21\nG1 X200 Y200\n"
        // No trailing newline; bare letters; words that only look like line numbers or tool changes.
        assertEquals(emptyList(), problems(high + "G1 Z22"))
        assertEquals(emptyList(), problems(high + "G1 X\nG1 E\nG1 Z22 E\n"))
        assertTrue(problems(column + "G1 Z21\nG1 X200 Y200\nG1 Z10\nN\n").one().contains("N may move"))
        assertTrue(problems(column + "G1 Z21\nG1 X200 Y200\nG1 Z10\nNOPE\n").one().contains("NOPE may move"))
        assertTrue(problems(column + "G1 Z21\nG1 X200 Y200\nG1 Z10\nTX\n").one().contains("TX may move"))
        assertTrue(problems(column + "G1 Z21\nG1 X200 Y200\nG1 Z10\nG00.5\n").one().contains("G0.5 may move"))
        // G92 naming Y alone, once printed; G19 arcs; an XZ arc before anything is printed above the nozzle.
        assertTrue(problems(high + "G92 Y0\n").one().contains("G92"))
        assertTrue(problems(high + "G19\nG2 Y10 Z5 J5 K0\n").any { "XY plane" in it })
        assertEquals(emptyList(), problems(Plates.HEADER + "; CHANGE_LAYER\nG18\nG2 X60 Z5 I5 K0\nG17\nG1 X10 Y10 Z5\n"))
    }

    @Test fun arcsGivenOddly() {
        val high = column + "G1 Z21\nG1 X200 Y200\n"
        // J alone, R bare, R zero, a radius arc to where it starts: the last three may go anywhere.
        assertEquals(emptyList(), problems(high + "G2 X200 Y210 J5\n"))
        for (arc in listOf("G2 X210 Y200 R", "G2 X210 Y200 R0", "G3 X200 Y200 R5"))
            assertTrue(problems(column + "G1 Z21\nG1 X200 Y200\nG1 Z10\n$arc\n").any { "may move" in it }, arc)
        // An arc extrusion crossing the plate's edge keeps only what is on the plate.
        assertEquals(emptyList(), problems(Plates.HEADER + "; CHANGE_LAYER\nG1 X250 Y128 Z0.2\nG2 X250 Y128 I10 J0 E2\n"))
    }

    @Test fun extrusionsCrossingEachEdge() {
        // Walls running off each side of the plate: the part on it counts (the toolhead coming down 40 mm inside is
        // refused), the part beyond does not (coming down 40 mm beyond its edge... is off the plate, so 30 mm in).
        for ((line, probe) in listOf(
            "G1 X240 Y128 Z0.2|G1 X270 Y128" to "X215 Y128", "G1 X20 Y128 Z0.2|G1 X-20 Y128" to "X45 Y128",
            "G1 X128 Y240 Z0.2|G1 X128 Y270" to "X128 Y215", "G1 X128 Y20 Z0.2|G1 X128 Y-20" to "X128 Y45")) {
            val (start, end) = line.split('|')
            val wall = (1..50).joinToString("") { "G1 Z${(it * 0.2 + 0.2).toString().take(4)}\n${start.substringBefore(" Z")}\n$end E1\n" }
            val g = Plates.HEADER + "; CHANGE_LAYER\n$start\n$end E1\n" + wall + "G1 Z15\nG1 $probe\nG1 Z0.2\n"
            assertTrue(problems(g).isNotEmpty(), line)
        }
    }

    @Test fun lowPurgeLinesAndCommands() {
        // A purge line 0.3 mm tall in the start sequence: a tool change at the first layer's height does not count it.
        val g = Plates.HEADER.replace("G1 Z2\n", "G1 X100 Y5 Z0.3\nG1 X150 Y5 E5\n") + "; CHANGE_LAYER\nG1 X100 Y100 Z0.2\nT1\nM9999\nG1 X100 Y100 Z0.2\nG1 X101 Y100 E1\n"
        assertEquals(emptyList(), problems(g))
    }

    @Test fun coderabbitsSecondRound() {
        // A checksum on the command word itself.
        assertTrue(problems(column + "G1 Z25\nN20 G28*33\n").any { "G28 drives the nozzle down" in it })
        // Homing after one first layer of an object (lower than a purge line) is refused too.
        val firstLayer = Plates.HEADER + "; start printing object, unique label id: 1\nG1 X50 Y50 Z0.2\nG1 X60 Y50 E1\n; stop printing object, unique label id: 1\n"
        assertTrue(problems(firstLayer + "G28\n").any { "G28 drives the nozzle down" in it })
        // A tall start deposit at one end does not make a low purge line at the other count.
        val start = Plates.HEADER.replace("G1 Z2\n", "G1 X230 Y230 Z0.2\n" + (1..15).joinToString("") { "G1 Z${it * 0.2}\nG1 X231 Y230 E0.5\n" } +
            "G1 X20 Y5 Z0.3\nG1 X100 Y5 E3\nG1 Z2\n")
        assertEquals(emptyList(), problems(start + "; CHANGE_LAYER\nG1 X60 Y6 Z0.2\nG1 X61 Y6 E1\n"))
        // Relative E carries the extruder on: E1 off the plate, then M82 and a move to E1 on it is a travel, which
        // leaves nothing for homing to hit; to E2 it is an extrusion, and homing then is refused.
        val eStart = Plates.HEADER + "; CHANGE_LAYER\nG92 E0\nM83\nG1 X10 Y-5 Z5\nG1 X12 Y-5 E1\nM82\n"
        assertEquals(emptyList(), problems(eStart + "G1 X50 Y50 E1\nG28\n"))
        assertTrue(problems(eStart + "G1 X50 Y50 E2\nG28\n").any { "G28 drives the nozzle down" in it })
        // An E reset or extrusion inside a block the printer may skip: absolute E is not known after it, so the
        // next move with E counts as an extrusion until an unconditional G92 E.
        val skipped = Plates.HEADER + "; CHANGE_LAYER\nG92 E0\nM82\nG1 X10 Y-5 Z5\nM622 J1\nG1 E5\nM623\n"
        assertTrue(problems(skipped + "G1 X50 Y50 E3\nG28\n").any { "G28" in it })
        assertEquals(emptyList(), problems(skipped + "G92 E0\nG1 X50 Y50 E0\nG28\n"))
        // A G92 E inside the block is no reset either.
        val reset = Plates.HEADER + "; CHANGE_LAYER\nM82\nG1 X10 Y-5 Z5\nM622 J1\nG92 E0\nM623\n"
        assertTrue(problems(reset + "G1 X50 Y50 E0\nG28\n").any { "G28" in it })
        // A block the printer may skip that leaves the modes changed.
        assertTrue(problems(column + "G1 Z21\nG1 X200 Y200\nM622 J1\nG91\nM623\n").any { "coordinate modes" in it })
        assertEquals(emptyList(), problems(column + "G1 Z21\nG1 X200 Y200\nM622 J1\nG91\nG1 Z1\nG90\nM623\nG1 X200 Y200 Z22\n"))
    }

    @Test fun planarCorners() {
        val sq = listOf(P2(0.0, 0.0), P2(10.0, 0.0), P2(10.0, 10.0), P2(0.0, 10.0))
        // Collinear touching cases of every end.
        assertTrue(Planar.segmentsIntersect(P2(5.0, 0.0), P2(15.0, 0.0), P2(0.0, 0.0), P2(10.0, 0.0)))
        assertTrue(Planar.segmentsIntersect(P2(0.0, 0.0), P2(10.0, 0.0), P2(5.0, 0.0), P2(15.0, 0.0)))
        assertTrue(Planar.segmentsIntersect(P2(-5.0, 0.0), P2(5.0, 0.0), P2(0.0, 0.0), P2(10.0, 0.0)))
        assertTrue(!Planar.segmentsIntersect(P2(0.0, 0.0), P2(1.0, 1.0), P2(3.0, 3.0), P2(4.0, 5.0)))
        assertEquals(0.0, Planar.hullHull(sq, sq))
        assertEquals(Double.POSITIVE_INFINITY, Planar.hullHull(emptyList(), sq))
        assertEquals(0.0, Planar.segmentHull(P2(5.0, 5.0), P2(50.0, 5.0), sq)) // starts inside
        assertEquals(0.0, Planar.segmentHull(P2(50.0, 5.0), P2(5.0, 5.0), sq)) // ends inside
        assertEquals(2.0, Planar.hullHull(listOf(P2(12.0, 0.0), P2(12.0, 10.0)), listOf(P2(14.0, 0.0), P2(14.0, 10.0))))
    }
}
