// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Shapes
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Studio slices for the connected printer's nozzle flow types (issue #142: an X2D with High Flow nozzles). */
class StudioNozzleFlowTest {
    private val x2d = "Bambu Lab X2D 0.4 nozzle"
    private val x1c = "Bambu Lab X1 Carbon 0.4 nozzle"
    private val profiles = studioTestProfiles.toMutableMap().apply {
        put("profiles/BBL.json", getValue("profiles/BBL.json").replace("""{"name":"Bambu Lab A1 mini 0.4 nozzle","sub_path":"machine/a1m.json"}""",
            """{"name":"Bambu Lab A1 mini 0.4 nozzle","sub_path":"machine/a1m.json"},{"name":"$x2d","sub_path":"machine/x2d.json"}"""))
        put("profiles/BBL/machine/x2d.json", """{"type":"machine","name":"$x2d","instantiation":"true","printer_model":"Bambu Lab X2D","nozzle_diameter":["0.4","0.4"],
            "extruder_type":["Direct Drive","Bowden"],"extruder_variant_list":["Direct Drive Standard,Direct Drive High Flow,Direct Drive E3D High Flow","Bowden Standard,Bowden High Flow"],
            "default_filament_profile":["Bambu PLA Basic @BBL X1C"],"printable_height":"325"}""")
        put("profiles/BBL/process/std.json", getValue("profiles/BBL/process/std.json").replace("\"Bambu Lab A1 mini 0.4 nozzle\"]", "\"Bambu Lab A1 mini 0.4 nozzle\",\"$x2d\"]"))
        put("profiles/BBL/filament/pla.json", getValue("profiles/BBL/filament/pla.json").replace("\"Bambu Lab A1 mini 0.4 nozzle\"]", "\"Bambu Lab A1 mini 0.4 nozzle\",\"$x2d\"]"))
    }
    private val gcode = "; total layer number: 1\nM83\n; CHANGE_LAYER\n; Z_HEIGHT: 0.2\n; FEATURE: Outer wall\nG1 X1 Y0 Z0.2 E0.5\n"
    private val jobs = mutableListOf<SliceJob>()
    private var fail: String? = null
    private val host = object : Platform by StudioTestHost(profiles) {
        override suspend fun slice(job: SliceJob, onLog: (String) -> Unit): SliceRun {
            jobs += job
            fail?.let { throw IllegalStateException(it) }
            return SliceRun(SliceOutcome(0, "Success."), 0, Zip.write(listOf("Metadata/plate_1.gcode" to gcode.encodeToByteArray())), 1, emptyList(), null)
        }
    }

    private fun studio(printer: String = x2d, block: suspend Studio.() -> Unit) = runBlocking {
        val s = Studio(host, this); s.load(printer).join()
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
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        assertIs<SliceState.Done>(sliced())
        setConnectedNozzles(x2d, null) // offline: the last nozzles stay
        assertIs<SliceState.Done>(state)
        assertEquals(listOf("High Flow", "High Flow"), nozzleVolumeTypes())
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        assertIs<SliceState.Done>(state)
        setConnectedNozzles(x2d, listOf("Standard", "High Flow"))
        assertEquals(SliceState.Idle, state)
    }

    @Test fun aNozzleTheProfileHasNoSettingsForIsRefusedBeforeSlicing() = studio {
        setConnectedNozzles(x2d, listOf("Standard", "E3D High Flow")) // the right extruder's list has no E3D variant
        assertEquals(SliceState.Failed("X2D 0.4 nozzle has no slicer settings for a E3D High Flow nozzle (the right nozzle the printer reports). " +
            "Fit a nozzle the profile supports."), sliced())
        assertTrue(jobs.isEmpty())
        setConnectedNozzles(x2d, listOf("E3D High Flow", "Standard"))
        assertNull(nozzleProblem())
        assertIs<SliceState.Done>(sliced())
    }

    @Test fun aPluginThatPredatesFlowTypesAsksForAnUpdate() = studio {
        fail = "Unsupported editor job field."
        setConnectedNozzles(x2d, listOf("High Flow", "High Flow"))
        assertEquals(SliceState.Failed("Your printer has High Flow nozzles, and this version of the Pandy slicer plugin only slices for Standard ones. " +
            "Update the Pandy slicer plugin and slice again."), sliced())
        setConnectedNozzles(x2d, null); setConnectedNozzles(null, null)
        assertEquals(SliceState.Failed("Unsupported editor job field."), sliced(), "a job without them: the plugin's own words")
    }
}
