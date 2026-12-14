// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.model.P2
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Every engine Pandy knows has its own sliced plates, and a test class running the checks on them. */
class SequenceEnginesTest {
    @Test fun everyKnownEngineHasPlates() {
        val covered = mapOf("bambu" to BambuSequenceFixtureTest::class, "orca" to OrcaSequenceFixtureTest::class)
        for (id in KNOWN_ENGINES) {
            assertTrue(id in covered, "engine $id has no by-object safety tests")
            assertTrue(javaClass.classLoader!!.getResource("sequence-$id/manifest.json") != null, "engine $id has no sliced plates (tools/sequence_fixtures.py --engine $id)")
        }
    }

    /** The plates between the two engines' rod rules really split them: one engine accepts, the other refuses. */
    @Test fun theRodBandPlatesSplitTheEngines() {
        fun results(id: String) = Json.parseToJsonElement(javaClass.classLoader!!.getResourceAsStream("sequence-$id/manifest.json")!!.readBytes().decodeToString())
            .jsonObject.filterKeys { it.endsWith("-rod-band") }.mapValues { it.value.jsonObject["result"]!!.jsonPrimitive.content }
        val bambu = results("bambu"); val orca = results("orca")
        assertEquals(6, bambu.size); assertEquals(bambu.keys, orca.keys)
        for (name in bambu.keys) assertTrue(bambu[name] != orca[name], "$name: both ${bambu[name]}")
    }
}

/** Bambu Studio 2.8, the plugin's Bambu engine: Bambu Studio counts objects level for the rod within dist_to_rod. */
class BambuSequenceFixtureTest : SequenceFixtureTest("bambu", rodReach = { it.distToRod },
    // Bambu Studio leaves the brim out of its check; the X1's first-layer scan between objects is the printer's own.
    stricter = setOf("X1C-brim-close", "X1C-first-layer-scan"))

/** OrcaSlicer 2.5.0, the plugin's Orca engine: Orca counts objects level for the rod within half the reach. */
class OrcaSequenceFixtureTest : SequenceFixtureTest("orca", rodReach = { it.radius / 2 },
    // As for Bambu Studio, and Orca's narrower level band on the A1s, where it lets the rod sweep over a taller object.
    stricter = setOf("X1C-brim-close", "X1C-first-layer-scan", "A1-rod-band", "A1M-rod-band"))

/**
 * The G-code check against an engine's real output (tools/sequence_fixtures.py --engine): every plate the engine
 * sliced passes (but for the plates Pandy is stricter on), the same plates with one unsafe change each do not, and
 * Pandy's plate check, with the engine's own rule for the rod, agrees with the engine on every plate it sliced or refused.
 */
private val PRINTER_MODELS = mapOf("X1C" to "Bambu Lab X1 Carbon", "P1S" to "Bambu Lab P1S", "A1" to "Bambu Lab A1", "A1M" to "Bambu Lab A1 mini",
    "P2S" to "Bambu Lab P2S", "H2D" to "Bambu Lab H2D")

abstract class SequenceFixtureTest(val engine: String, val rodReach: (Clearance) -> Double, stricter: Set<String>) {
    /**
     * PANDY_SEQUENCE_PLATES: a folder of plates made with `tools/sequence_fixtures.py --engine E ... --random`, used
     * instead of the stored ones by the test class of PANDY_SEQUENCE_ENGINE (bambu when not set).
     */
    private val folder = System.getenv("PANDY_SEQUENCE_PLATES")?.takeIf { (System.getenv("PANDY_SEQUENCE_ENGINE") ?: "bambu") == engine }?.let(::File)
    private val manifest: JsonObject by lazy { Json.parseToJsonElement(resource("sequence/manifest.json").decodeToString()).jsonObject }
    private fun resource(name: String) = folder?.let { File(it, name.removePrefix("sequence/")).readBytes() }
        ?: requireNotNull(javaClass.classLoader!!.getResourceAsStream(name.replace("sequence/", "sequence-$engine/"))) { name }.readBytes()
    private fun gcode(name: String) = GZIPInputStream(resource("sequence/$name").inputStream()).readBytes().decodeToString()
    /** Plates the engine slices that Pandy refuses. */
    private val stricter = if (folder != null) emptySet() else stricter
    private val accepted get() = manifest.filterValues { it.jsonObject["result"]!!.jsonPrimitive.content == "accepted" }.filterKeys { it !in stricter }
    private val byObject get() = accepted.filterValues { it.jsonObject["print_sequence"]!!.jsonPrimitive.content == "by object" }

    @Test fun everyPlateRanAsExpected() {
        if (folder != null) { assertTrue(manifest.isNotEmpty(), "no plates in $folder"); return }
        assertTrue(manifest.size >= 20, "fixtures: ${manifest.keys}")
        for ((name, e) in manifest) e.jsonObject["expected"]!!.jsonPrimitive.content.takeIf { it != "either" }?.let { assertEquals(it, e.jsonObject["result"]!!.jsonPrimitive.content, name) }
        for (printer in listOf("X1C", "P1S", "A1", "A1M", "P2S", "H2D")) {
            assertTrue("$printer-by-object" in byObject, printer)
            for (case in listOf("too-close", "too-tall", "edge-accepted", "edge-refused", "rod-exact", "rod-over", "rod-band"))
                assertTrue("$printer-$case" in manifest, "$engine: $printer-$case")
        }
        for (name in stricter) assertTrue(name in manifest, "$engine: $name")
    }

    @Test fun everySlicedPlatePasses() {
        for ((name, e) in accepted) {
            val text = gcode(e.jsonObject["gcode"]!!.jsonPrimitive.content)
            assertEquals(emptyList(), SequenceGcode.problems(text), name)
            assertEquals(emptyList(), Safety.problems(text), name)
        }
    }

    /**
     * Pandy's plate check as Studio runs it (the wider of both engines' rules for the rod) refuses every plate this
     * engine refused; and the plates between the two engines' rod rules, whichever engine accepted them.
     */
    @Test fun thePlateCheckRefusesWhatEitherEngineRefuses() {
        for ((name, e) in manifest) {
            val o = e.jsonObject
            if (o["print_sequence"]!!.jsonPrimitive.content != "by object") continue
            val refusedHere = o["result"]!!.jsonPrimitive.content == "refused"
            if (!refusedHere && !name.endsWith("-rod-band")) continue
            val model = PRINTER_MODELS.getValue(o["printer"]!!.jsonPrimitive.content)
            val c = Clearance.KNOWN.getValue(model)
            val objects = footprints(o)
            assertTrue(SequentialPlate.check(objects, c).isNotEmpty(), "$engine: $name passes Pandy's plate check")
        }
    }

    private fun footprints(o: JsonObject) = o["objects"]!!.jsonArray.map { it.jsonObject }.map { b ->
        val (sx, sy, h) = b["size"]!!.jsonArray.map { it.jsonPrimitive.double }
        val (cx, cy) = b["centre"]!!.jsonArray.map { it.jsonPrimitive.double }
        Footprint(b["name"]!!.jsonPrimitive.content, listOf(P2(cx - sx / 2, cy - sy / 2), P2(cx + sx / 2, cy - sy / 2), P2(cx + sx / 2, cy + sy / 2), P2(cx - sx / 2, cy + sy / 2)), h.toFloat().toDouble())
    }

    /** What the engine sliced and Pandy is stricter on is refused by the G-code check. */
    @Test fun platesPandyIsStricterOnAreRefused() {
        if (folder != null) return
        for (name in stricter) {
            val e = manifest.getValue(name).jsonObject
            assertEquals("accepted", e["result"]!!.jsonPrimitive.content, name)
            assertTrue(SequenceGcode.problems(gcode(e["gcode"]!!.jsonPrimitive.content)).isNotEmpty(), name)
        }
    }

    @Test fun aBrimTooNearAnotherObjectIsRefused() {
        if (folder != null) return
        val p = SequenceGcode.problems(gcode(manifest.getValue("X1C-brim-close").jsonObject["gcode"]!!.jsonPrimitive.content))
        assertTrue(p.isNotEmpty() && p.all { "the toolhead, 68 mm round the nozzle at Z 0.2 mm" in it }, "$p")
    }

    @Test fun theFirstLayerScanBetweenObjectsIsRefused() {
        if (folder != null) return
        val p = SequenceGcode.problems(gcode(manifest.getValue("X1C-first-layer-scan").jsonObject["gcode"]!!.jsonPrimitive.content))
        assertTrue(p.first().contains("first-layer scan"), "$p")
    }

    @Test fun theFileNamesItsPrinterAndSequence() {
        for ((name, e) in accepted) {
            val s = SequenceGcode.settings(gcode(e.jsonObject["gcode"]!!.jsonPrimitive.content))
            assertEquals(e.jsonObject["print_sequence"]!!.jsonPrimitive.content, s.sequence, name)
            assertTrue(s.clearance.radius >= 60.0 && s.maxX > 170.0, name)
        }
    }

    /** Pandy's plate check, with the engine's rule for the rod, refuses exactly the plates the engine refused. */
    @Test fun plateCheckAgreesWithTheEngine() {
        for ((name, e) in manifest) {
            val o = e.jsonObject
            if (o["print_sequence"]!!.jsonPrimitive.content != "by object") continue
            val model = mapOf("X1C" to "Bambu Lab X1 Carbon", "P1S" to "Bambu Lab P1S", "A1" to "Bambu Lab A1", "A1M" to "Bambu Lab A1 mini",
                "P2S" to "Bambu Lab P2S", "H2D" to "Bambu Lab H2D").getValue(o["printer"]!!.jsonPrimitive.content)
            val objects = o["objects"]!!.jsonArray.map { it.jsonObject }.map { b ->
                val (sx, sy, h) = b["size"]!!.jsonArray.map { it.jsonPrimitive.double }
                val (cx, cy) = b["centre"]!!.jsonArray.map { it.jsonPrimitive.double }
                // Heights as a mesh holds them, in single precision, as Bambu Studio compares them.
                Footprint(b["name"]!!.jsonPrimitive.content, listOf(P2(cx - sx / 2, cy - sy / 2), P2(cx + sx / 2, cy - sy / 2), P2(cx + sx / 2, cy + sy / 2), P2(cx - sx / 2, cy + sy / 2)), h.toFloat().toDouble())
            }
            // The skirt as the engine sliced it: one round each object (Bambu Studio's skirt_per_object, Orca's
            // skirt_type perobject; the plate asks Orca for it, whose profiles default to one round them all).
            val skirt = if (o["case"]!!.jsonPrimitive.content == "by-object-skirt")
                SequentialPlate.skirtReach(mapOf("skirt_per_object" to "1", "skirt_type" to "perobject", "skirt_loops" to "2",
                    "skirt_distance" to "3", "skirt_height" to "1", "nozzle_diameter" to "0.4", "initial_layer_print_height" to "0.2", "initial_layer_line_width" to "0.5")::get) else 0.0
            val brim = if (o["case"]!!.jsonPrimitive.content.startsWith("brim")) SequentialPlate.brimReach(mapOf("brim_type" to "outer_only", "brim_width" to "5")::get) else 0.0
            val c = Clearance.KNOWN.getValue(model)
            val problems = SequentialPlate.check(objects, c, skirt, brim, rodReach(c))
            assertEquals(o["result"]!!.jsonPrimitive.content == "refused" || name == "X1C-brim-close", problems.isNotEmpty(), "$name: ${problems.map { it.message(objects.map { it.name }) }}")
        }
    }

    // One unsafe change at a time to plates Bambu Studio sliced by object.

    private fun lines(text: String) = text.split('\n').toMutableList()
    private fun starts(l: List<String>) = l.withIndex().filter { it.value.startsWith("; start printing object") }.map { it.index }

    @Test fun travellingBetweenObjectsLowIsRefused() {
        if (folder != null) return
        for ((name, e) in byObject) {
            val l = lines(gcode(e.jsonObject["gcode"]!!.jsonPrimitive.content))
            val stop = l.withIndex().filter { it.value.startsWith("; stop printing object") }.map { it.index }
            // The last stop of the first object, and the lift and travel after it, which now stay at 1 mm.
            val labels = l.filter { it.startsWith("; start printing object") }.distinct()
            val firstLabel = labels.first().substringAfter("id:").trim()
            val end = stop.last { l[it].endsWith(firstLabel) }
            var i = end + 1
            while (!l[i].startsWith("; start printing object")) { l[i] = l[i].replace(Regex("Z[0-9.]+"), "Z1"); i++ }
            val p = SequenceGcode.problems(l.joinToString("\n"))
            assertTrue(p.isNotEmpty(), name)
        }
    }

    @Test fun movingAnObjectNextToAnotherIsRefused() {
        if (folder != null) return
        for ((name, e) in byObject) {
            if (!name.endsWith("-by-object")) continue
            val l = lines(gcode(e.jsonObject["gcode"]!!.jsonPrimitive.content))
            // The tall object prints last, beside the short one: move it 30 mm closer.
            val firstOfLast = starts(l).first { l[it] == l[starts(l).last()] }
            for (i in firstOfLast until l.size) if (l[i].startsWith("G1 ") || l[i].startsWith("G0 ") || l[i].startsWith("G2 ") || l[i].startsWith("G3 "))
                l[i] = l[i].replace(Regex("X(-?[0-9.]+)")) { m -> "X" + String.format(java.util.Locale.ROOT, "%.3f", m.groupValues[1].toDouble() - 30.0) }
            val p = SequenceGcode.problems(l.joinToString("\n"))
            assertTrue(p.any { "toolhead" in it }, "$name: $p")
        }
    }

    @Test fun homingOrUnknownCommandsAfterAnObjectAreRefused() {
        if (folder != null) return
        for ((name, e) in byObject) {
            for (insert in listOf("G28", "G29", "T2", "M9999", "G3 Z5 X100 Y100 R10")) {
                val l = lines(gcode(e.jsonObject["gcode"]!!.jsonPrimitive.content))
                // Once the second object's first layer is printing, with the first object finished and taller than it.
                val first = l[starts(l).first()]
                val second = starts(l).first { l[it] != first }
                val at = (second until l.size).first { l[it].startsWith("G1 X") && " E" in l[it] } + 1
                l.add(at, insert)
                val p = SequenceGcode.problems(l.joinToString("\n"))
                assertTrue(p.isNotEmpty(), "$name + $insert")
            }
        }
    }

    @Test fun byLayerPlatesRefuseHomingMidPrint() {
        if (folder != null) return
        val l = lines(gcode(manifest.getValue("X1C-by-layer").jsonObject["gcode"]!!.jsonPrimitive.content))
        val mid = l.indexOfFirst { it.startsWith("; Z_HEIGHT: 5") }
        l.add(mid, "G28")
        assertTrue(SequenceGcode.problems(l.joinToString("\n")).first().contains("G28 drives the nozzle down"))
    }

    /**
     * Every sliced file in PANDY_GCODE_CORPUS (a folder searched for *.gcode and *.gcode.3mf, e.g. the slicer plugin's
     * equivalence runs) passes: the check must not refuse what Bambu Studio and the engine produce. Skipped without it.
     */
    @Test fun corpusPasses() {
        // Engine-independent: any folder of sliced files, from either engine; run once, by the Bambu class.
        val root = System.getenv("PANDY_GCODE_CORPUS")?.takeIf { engine == "bambu" }?.let(::File) ?: return
        val limit = System.getenv("PANDY_GCODE_CORPUS_LIMIT")?.toIntOrNull() ?: Int.MAX_VALUE
        val seen = HashSet<String>()
        var checked = 0; var byObjectFiles = 0
        val failures = mutableListOf<String>()
        val files = root.walkTopDown().filter { it.isFile && (it.name.endsWith(".gcode") || it.name.endsWith(".gcode.3mf")) }.sortedBy { it.path }
        for (f in files) {
            if (checked >= limit) break
            // A damaged archive fails the run: it must not drop out of the count unnoticed.
            val texts = if (f.name.endsWith(".3mf")) runCatching {
                ZipFile(f).use { z -> z.entries().asSequence().filter { it.name.matches(Regex("Metadata/plate_\\d+\\.gcode")) }.map { z.getInputStream(it).readBytes().decodeToString() }.toList() }
            }.getOrElse { e -> failures += "${f.path}: unreadable (${e.message})"; emptyList() } else listOf(f.readText())
            for (t in texts) {
                // Sliced files only: the printers' own snippets (AMS load sequences and the like) are no prints.
                if (!t.contains("; CONFIG_BLOCK_START") && !t.contains("; HEADER_BLOCK_START")) continue
                if (!seen.add(t.length.toString() + ":" + t.hashCode())) continue
                checked++
                if (SequenceGcode.settings(t).sequence == "by object") byObjectFiles++
                val p = SequenceGcode.problems(t)
                if (p.isNotEmpty()) failures += "${f.path}: ${p.first()}"
            }
        }
        println("corpus: $checked distinct files, $byObjectFiles by object, ${failures.size} refused")
        failures.take(40).forEach(::println)
        if (failures.isNotEmpty()) fail("${failures.size} of $checked files refused; first: ${failures.first()}")
        assertTrue(checked > 0, "no sliced plates found in $root")
    }
}
