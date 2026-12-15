// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.slicer.SliceOutcome
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import io.github.gccammelli.pandy.studio.slicer.pluginRequest
import io.github.gccammelli.pandy.studio.ui.StudioTestHost
import io.github.gccammelli.pandy.studio.ui.studioTestProfiles
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Studio slices for the connected printer's nozzle flow types (issue #142: an X2D with High Flow nozzles). */
class StudioNozzleFlowTest {
    private val x2d = "Bambu Lab X2D 0.4 nozzle"
    private val x1c = "Bambu Lab X1 Carbon 0.4 nozzle"
    private val h2s = "Bambu Lab H2S 0.4 nozzle"
    /** A two-extruder profile whose variant and extruder lists cover only the left one. */
    private val short = "Bambu Lab X2D short 0.4 nozzle"
    private val profiles = studioTestProfiles.toMutableMap().apply {
        put("profiles/BBL.json", getValue("profiles/BBL.json").replace("""{"name":"Bambu Lab A1 mini 0.4 nozzle","sub_path":"machine/a1m.json"}""",
            """{"name":"Bambu Lab A1 mini 0.4 nozzle","sub_path":"machine/a1m.json"},{"name":"$x2d","sub_path":"machine/x2d.json"},""" +
                """{"name":"$h2s","sub_path":"machine/h2s.json"},{"name":"$short","sub_path":"machine/short.json"}"""))
        put("profiles/BBL/machine/h2s.json", """{"type":"machine","name":"$h2s","instantiation":"true","printer_model":"Bambu Lab H2S","nozzle_diameter":["0.4"],
            "extruder_variant_list":"Direct Drive Standard,Direct Drive High Flow","default_filament_profile":["Bambu PLA Basic @BBL X1C"],"printable_height":"325"}""")
        put("profiles/BBL/machine/short.json", """{"type":"machine","name":"$short","instantiation":"true","printer_model":"Bambu Lab X2D","nozzle_diameter":["0.4","0.4"],
            "extruder_type":["Direct Drive"],"extruder_variant_list":["Direct Drive Standard,Direct Drive High Flow"],
            "default_filament_profile":["Bambu PLA Basic @BBL X1C"],"printable_height":"325"}""")
        put("profiles/BBL/machine/x2d.json", """{"type":"machine","name":"$x2d","instantiation":"true","printer_model":"Bambu Lab X2D","nozzle_diameter":["0.4","0.4"],
            "extruder_type":["Direct Drive","Bowden"],"extruder_variant_list":["Direct Drive Standard,Direct Drive High Flow,Direct Drive E3D High Flow","Bowden Standard,Bowden High Flow"],
            "default_filament_profile":["Bambu PLA Basic @BBL X1C"],"printable_height":"325"}""")
        for (f in listOf("profiles/BBL/process/std.json", "profiles/BBL/filament/pla.json"))
            put(f, getValue(f).replace("\"Bambu Lab A1 mini 0.4 nozzle\"]", "\"Bambu Lab A1 mini 0.4 nozzle\",\"$x2d\",\"$h2s\",\"$short\"]"))
    }
    private val gcode = "; total layer number: 1\nM83\n; CHANGE_LAYER\n; Z_HEIGHT: 0.2\n; FEATURE: Outer wall\nG1 X1 Y0 Z0.2 E0.5\n"
    private val jobs = mutableListOf<SliceJob>()
    private var fail: String? = null
    /** A plugin that takes the field but slices for Standard nozzles anyway. */
    private var ignoreTypes = false
    private var noGcode = false
    private var failWithoutMessage = false
    private val host = object : Platform by StudioTestHost(profiles) {
        override suspend fun slice(job: SliceJob, onLog: (String) -> Unit): SliceRun {
            jobs += job
            fail?.let { throw IllegalStateException(it) }
            if (failWithoutMessage) throw IllegalStateException()
            val numbers = mapOf("Standard" to 0, "High Flow" to 1, "TPU High Flow" to 3, "E3D High Flow" to 5)
            val types = job.nozzleVolumeTypes?.takeUnless { ignoreTypes } ?: listOf("Standard", "Standard")
            val info = """<config><plate><metadata key="index" value="1"/><metadata key="nozzle_volume_type" value="${types.joinToString(" ") { numbers.getValue(it).toString() }}"/></plate></config>"""
            val gcodeFile = if (noGcode) emptyList() else listOf("Metadata/plate_1.gcode" to gcode.encodeToByteArray())
            return SliceRun(SliceOutcome(0, "Success."), 0, Zip.write(gcodeFile + ("Metadata/slice_info.config" to info.encodeToByteArray())), 1, emptyList(), null)
        }
    }

    private fun studio(printer: String = x2d, block: suspend Studio.() -> Unit) = runBlocking {
        val s = Studio(host, this); s.load(printer, preferRequested = true).join()
        assertEquals(printer, s.printer?.name)
        s.addSample("cube", Shapes.box(10f, 10f, 10f))
        s.block()
    }

    private suspend fun Studio.sliced(): SliceState { slice(); while (state is SliceState.Running) yield(); return state }

    @Test fun aPlateForTheConnectedPrinterIsSlicedForItsHighFlowNozzles() = studio {
        setConnectedNozzles(x2d, listOf("High Flow", "Standard"))
        assertEquals(listOf("High Flow", "Standard"), job()!!.nozzleVolumeTypes)
        val done = assertIs<SliceState.Done>(sliced())
        assertEquals(listOf("High Flow", "Standard"), done.nozzleVolumeTypes)
        assertEquals(listOf("High Flow", "Standard"), jobs.single().nozzleVolumeTypes)
        val request = Json.parseToJsonElement(jobs.single().pluginRequest()).jsonObject
        assertEquals(listOf("High Flow", "Standard"), request.getValue("nozzle_volume_type").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("--load-settings", "machine.json;process.json", "--load-filaments", "filament1.json", "--nozzle-volume-type",
            "High Flow,Standard", "--slice", "0", "--export-3mf", "out.gcode.3mf", "model.3mf"), jobs.single().arguments())
    }

    @Test fun standardOrUnknownNozzlesSendTheJobAsBefore() = studio {
        for (types in listOf(null, listOf("Standard", "Standard"))) {
            setConnectedNozzles(x2d, types)
            val job = job()!!
            assertNull(job.nozzleVolumeTypes, "$types")
            assertFalse("nozzle_volume_type" in Json.parseToJsonElement(job.pluginRequest()).jsonObject, "an old plugin takes it")
            assertEquals(SliceJob(job.model3mf, job.printer, job.process, job.filaments, job.processOverrides, job.filamentOverrides, job.printerIncludes).arguments(), job.arguments())
        }
        setConnectedNozzles(null, null)
        assertNull(job()!!.nozzleVolumeTypes)
    }

    @Test fun anotherPrinterThanTheConnectedOneIsSlicedForStandardNozzles() = studio(x1c) {
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        assertNull(job()!!.nozzleVolumeTypes)
        // A list that doesn't fit the printer's extruders is never sent.
        setConnectedNozzles(x1c, listOf("High Flow", "High Flow"))
        assertNull(job()!!.nozzleVolumeTypes)
        setConnectedNozzles(x1c, listOf("High Flow"))
        assertEquals(listOf("High Flow"), job()!!.nozzleVolumeTypes)
    }

    @Test fun newNozzlesMakeTheSliceStaleButAPrinterThatStopsReportingDoesNot() = studio {
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"), "A")
        assertIs<SliceState.Done>(sliced())
        setConnectedNozzles(x2d, null, "A") // offline: the last nozzles stay
        assertIs<SliceState.Done>(state)
        assertEquals(listOf("High Flow", "High Flow"), nozzleVolumeTypes())
        setConnectedNozzles(null, listOf("High Flow", null), "A") // nozzle size and one type unreported: still the same
        assertIs<SliceState.Done>(state)
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"), "A")
        assertIs<SliceState.Done>(state)
        // One nozzle reports a change while the other is quiet: that change counts.
        setConnectedNozzles(x2d, listOf("Standard", null), "A")
        assertEquals(SliceState.Idle, state)
        assertEquals(listOf("Standard", "High Flow"), nozzleVolumeTypes(), "the new Standard, and the High Flow the other said before")
        assertEquals(listOf("--nozzle-volume-type", "Standard,High Flow"), job()!!.arguments().let { it.subList(4, 6) })
        // A Standard reading counts even while the sizes are quiet (the app then passes Standard, not null).
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"), "A")
        assertIs<SliceState.Done>(sliced())
        setConnectedNozzles(x2d, listOf("Standard", null), "A")
        assertEquals(SliceState.Idle, state)
        // A 0.2 mm nozzle whose size goes quiet: unknown flow, so the Standard slice stays.
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "A")
        assertIs<SliceState.Done>(sliced())
        setConnectedNozzles(x2d, listOf(null, "Standard"), "A")
        assertIs<SliceState.Done>(state)
        setConnectedNozzles(x2d, listOf("Standard", "Standard"), "A")
        assertIs<SliceState.Done>(state)
        // Without a serial nothing is kept.
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        setConnectedNozzles(x2d, null)
        assertNull(nozzleVolumeTypes())
        setConnectedNozzles(null, null, "B")
        assertNull(nozzleVolumeTypes())
    }

    @Test fun aNozzleTheProfileHasNoSettingsForIsRefusedBeforeSlicing() = studio {
        setConnectedNozzles(x2d, listOf("Standard", "E3D High Flow")) // the right extruder's list has no E3D variant
        assertEquals(SliceState.Failed("X2D 0.4 nozzle has no slicer settings for an E3D High Flow nozzle (the right nozzle the printer reports). " +
            "Fit a nozzle the profile supports."), sliced())
        assertTrue(jobs.isEmpty())
        setConnectedNozzles(x2d, listOf("E3D High Flow", "Standard"))
        assertNull(nozzleProblem())
        assertIs<SliceState.Done>(sliced())
    }

    @Test fun theSlicedFileIsCheckedNotJustTheRequest() = studio {
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        ignoreTypes = true
        assertEquals(SliceState.Failed("The slicer didn't slice this plate for your printer's High Flow nozzles. Update the Pandy slicer plugin and slice again.", pluginUpdate = true), sliced())
        ignoreTypes = false
        assertEquals(listOf("High Flow", "High Flow"), assertIs<SliceState.Done>(sliced()).nozzleVolumeTypes)
        assertEquals(listOf("High Flow", "Standard"), io.github.gccammelli.pandy.studio.slicer.slicedNozzleVolumeTypes(mapOf("Metadata/slice_info.config" to
            """<metadata key="nozzle_volume_type" value="1 0"/>""".encodeToByteArray())))
        assertEquals(listOf("TPU High Flow", "7"), io.github.gccammelli.pandy.studio.slicer.slicedNozzleVolumeTypes(mapOf("Metadata/slice_info.config" to
            """<metadata key="nozzle_volume_type" value="3 7"/>""".encodeToByteArray())))
        assertNull(io.github.gccammelli.pandy.studio.slicer.slicedNozzleVolumeTypes(emptyMap()))
    }

    @Test fun anotherPrinterOfTheSameModelDoesNotInheritTheNozzles() = studio {
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"), "A")
        setConnectedNozzles(x2d, null, "A")
        assertEquals(listOf("High Flow", "High Flow"), nozzleVolumeTypes(), "A went quiet: its nozzles stay")
        setConnectedNozzles(x2d, null, "B")
        assertNull(nozzleVolumeTypes(), "B hasn't said")
    }

    @Test fun theProfileDecidesWhichNozzlesItHasSettingsFor() {
        studio(x1c) { setConnectedNozzles(x1c, listOf("TPU High Flow")); assertNull(nozzleProblem(), "no variant list: the slicer decides") }
        studio(h2s) {
            setConnectedNozzles(h2s, listOf("High Flow")); assertNull(nozzleProblem())
            setConnectedNozzles(h2s, listOf("TPU High Flow"))
            assertEquals("H2S 0.4 nozzle has no slicer settings for a TPU High Flow nozzle (the nozzle the printer reports). Fit a nozzle the profile supports.", nozzleProblem())
        }
        studio(short) {
            setConnectedNozzles(short, listOf("High Flow", "Standard")); assertNull(nozzleProblem())
            setConnectedNozzles(short, listOf("TPU High Flow", "Standard"))
            assertEquals("X2D short 0.4 nozzle has no slicer settings for a TPU High Flow nozzle (the left nozzle the printer reports). Fit a nozzle the profile supports.", nozzleProblem())
            setConnectedNozzles(short, listOf("Standard", "High Flow"))
            assertEquals("X2D short 0.4 nozzle has no slicer settings for a High Flow nozzle (the right nozzle the printer reports). Fit a nozzle the profile supports.", nozzleProblem())
        }
        studio { setConnectedNozzles(x2d, null); assertNull(nozzleVolumeTypes()); assertNull(nozzleProblem()) }
    }

    @Test fun theJobChecksItsVolumeTypes() = studio {
        val lib = library!!
        fun job(printer: String, types: List<String>?, overrides: Map<String, Setting> = emptyMap(), includes: Map<String, Setting> = emptyMap()) =
            SliceJob(byteArrayOf(1), printer, "0.20mm Standard @BBL X1C", listOf("Bambu PLA Basic @BBL X1C"), overrides, printerIncludes = includes, nozzleVolumeTypes = types)
        assertTrue(job(x2d, listOf("High Flow", "Standard")).resolvedFiles(lib).isNotEmpty())
        assertTrue(job(x2d, null).resolvedFiles(lib).isNotEmpty())
        assertTrue(job(h2s, listOf("High Flow")).resolvedFiles(lib).isNotEmpty(), "a one-value nozzle_diameter")
        assertFailsWith<IllegalArgumentException> { job(x2d, listOf("High Flow")).resolvedFiles(lib) }
        assertTrue(job(x2d, listOf("High Flow"), overrides = mapOf("nozzle_diameter" to Setting.One("0.4"))).resolvedFiles(lib).isNotEmpty())
        assertTrue(job(x1c, listOf("High Flow", "High Flow"), includes = mapOf("nozzle_diameter" to Setting.Many(listOf("0.4", "0.4")))).resolvedFiles(lib).isNotEmpty())
        assertFailsWith<IllegalArgumentException> { job("Bambu Lab Nothing", listOf("High Flow")).checkNozzles(lib) }
        for (bad in listOf(emptyList(), listOf("High Flow", "High Flow", "High Flow"), listOf("Hybrid")))
            assertFailsWith<IllegalArgumentException>("$bad") { job(x2d, bad) }
        assertEquals(job(x2d, listOf("High Flow", "Standard")), job(x2d, listOf("High Flow", "Standard")))
        assertEquals(job(x2d, listOf("High Flow", "Standard")).hashCode(), job(x2d, listOf("High Flow", "Standard")).hashCode())
        assertFalse(job(x2d, listOf("High Flow", "Standard")) == job(x2d, null))
        assertFalse(job(x2d, listOf("High Flow", "Standard")).hashCode() == job(x2d, null).hashCode())
    }

    @Test fun slicedFilesThatDontSayAreStandard() {
        fun info(xml: String) = io.github.gccammelli.pandy.studio.slicer.slicedNozzleVolumeTypes(mapOf("Metadata/slice_info.config" to xml.encodeToByteArray()))
        assertNull(info("""<metadata key="index" value="1"/>"""))
        assertNull(info("""<metadata key="nozzle_volume_type" value=" "/>"""))
        assertEquals(listOf("High Flow", "Standard"), info("""<metadata key="nozzle_volume_type" value="1,0"/>"""))
        assertEquals("Standard", io.github.gccammelli.pandy.nozzleFlowName(null))
        assertEquals("High Flow", io.github.gccammelli.pandy.nozzleFlowName(listOf("High Flow")))
    }

    @Test fun aPluginErrorWithoutAMessageIsStillShown() = studio {
        fail = ""
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        assertEquals(SliceState.Failed(""), sliced(), "an empty message: the plugin's, as before")
        fail = null; failWithoutMessage = true
        assertEquals(SliceState.Failed("java.lang.IllegalStateException"), sliced())
        failWithoutMessage = false; noGcode = true
        assertEquals(listOf("High Flow", "High Flow"), assertIs<SliceState.Done>(sliced()).nozzleVolumeTypes, "a file without G-code still says its nozzles")
        // A profile problem found after a slice ran stops it.
        setConnectedNozzles(x2d, listOf("Standard", "E3D High Flow"))
        assertIs<SliceState.Failed>(sliced())
    }

    @Test fun aPluginThatPredatesFlowTypesAsksForAnUpdate() = studio {
        fail = "Unsupported editor job field."
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        assertEquals(SliceState.Failed("Your printer has High Flow nozzles, and this version of the Pandy slicer plugin only slices for Standard ones. " +
            "Update the Pandy slicer plugin and slice again.", pluginUpdate = true), sliced(), "the update is offered right there")
        setConnectedNozzles(null, null)
        assertEquals(SliceState.Failed("Unsupported editor job field."), sliced(), "a job without them: the plugin's own words")
    }
}
