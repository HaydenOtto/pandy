package io.github.gccammelli.pandy

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

class H3cTest {
    @Test fun rackKeepsTheNinePhysicalAddressesAndBothClimateZones() {
        val p = h3cPrinter()
        val (a, spools) = p.ams.single()
        assertEquals("AMS 3H", a.model)
        assertEquals(32, a.amsId())
        assertEquals(9, spools.size)
        assertEquals(9, spools.map { it?.entityId }.toSet().size)
        assertTrue(spools.first()!!.empty)
        assertEquals("Bambu Support W", spools[5]!!.name)
        assertEquals(0xFFFFD141L, spools.last()!!.color)
        assertEquals("Tool 4", p.activeSpool()?.first)
        assertEquals(listOf(40, 47), p.rackZones(a).map { it.humidity })
        assertEquals(listOf(6, 8), p.rackZones(a).single { it.dryer }.slots)
        assertEquals(0, p.rackZones(a).last().minutes)
        assertFalse(a.supportsDrying())
        assertTrue(p.external.isEmpty())
        assertEquals(9, p.printTools.size)
        assertFalse(p.printTools.first().external)
        val tool = p.printTools.single { it.mounted }
        assertEquals(4, tool.number)
        assertEquals(220, tool.temperature)
        assertEquals(220, tool.target)
        assertEquals(220.0, p.nozzle)
        assertEquals(220.0, p.nozzleTarget)
        assertEquals(36.0, p.chamber)
        assertEquals("Ext 8", p.printTools[7].input)
        assertEquals("TPU 2.85", p.printTools[7].kind)
        for (i in spools.indices) {
            assertEquals(i, a.slotForTrayId(a.trayId(i)))
            assertNull(a.slotForTrayId(128 + i))
        }
        assertFalse(p.loadedTrayIds().any { it in 128..135 })
    }

    @Test fun toolSwapAndSparseZoneUpdateKeepTheOtherSlots() {
        val update = json.parseToJsonElement("""
            {"print":{"command":"push_status","msg":1,
              "device":{"nozzle":{"info":[{"id":19,"addr_id":3},{"id":0,"addr_id":8}]}},
              "ams":{"ams":[{"id":"32","zone_info":[{"zone_id":0,"dry_time":23}],"tray":[{"id":"6","state":256}]}]}}}
        """).jsonObject
        val p = h3cPrinter(mergeReport(h3cStatus(), update, h3c = true))
        assertEquals(9, p.printTools.size)
        assertEquals(9, p.printTools.single { it.mounted }.number)
        assertEquals("Tool 9", p.activeSpool()?.first)
        assertTrue(p.ams.single().second[6]!!.empty)
        assertEquals(listOf(0, 23), p.rackZones(p.ams.single().first).map { it.minutes })
    }

    @Test fun sparseEmptyArraysPreserveTheRackUntilAFullReport() {
        val empty = json.parseToJsonElement("""
            {"print":{"command":"push_status","msg":1,"device":{"nozzle":{"info":[]}}}}
        """).jsonObject
        val p = h3cPrinter(mergeReport(h3cStatus(), empty, h3c = true))
        assertEquals(9, p.printTools.size)
        assertEquals(220.0, p.nozzle)
        val parked = json.parseToJsonElement("""
            {"print":{"command":"push_status","msg":0,"device":{"nozzle":{"info":[]}}}}
        """).jsonObject
        val idle = h3cPrinter(mergeReport(h3cStatus(), parked, h3c = true))
        assertTrue(idle.printTools.isEmpty())
        assertNull(idle.nozzle)
        for (key in listOf("sensor.nozzle_diameter", "sensor.nozzle_type")) {
            assertTrue(key in idle.info.ids)
            assertNull(idle.state(key))
        }
    }

    @Test fun pickupBeforeReturnWaitsForTheNewTemperature() {
        fun update(info: String) = json.parseToJsonElement("""
            {"print":{"msg":1,"device":{"nozzle":{"info":[$info]}}}}
        """).jsonObject
        val pickup = update("""{"id":0,"addr_id":7}""")
        val swapped = mergeReport(h3cStatus(), pickup, h3c = true)
        val p = h3cPrinter(swapped)
        assertEquals(8, p.printTools.single { it.mounted }.number)
        assertEquals("TPU 2.85", p.state("sensor.nozzle_type"))
        assertNull(p.nozzle)
        assertNull(p.nozzleTarget)
        val reading = update("""{"id":0,"temp":14418140}""")
        val live = h3cPrinter(mergeReport(swapped, reading, h3c = true))
        assertEquals(220.0, live.nozzle)
        assertEquals(9, live.printTools.size)
        assertEquals(1, h3cPrinter(mergeReport(h3cStatus(), pickup)).printTools.size)
    }

    @Test fun virtualInputsKeepTheirOwnToolNumberWithoutPhantomEmptyHolders() {
        val delta = json.parseToJsonElement("""
            {"print":{"msg":1,"vir_slot":[{"id":"248","tray_type":"TPU"},{"id":"255","tray_type":"ABS"}]}}
        """).jsonObject
        val p = h3cPrinter(mergeReport(h3cStatus(), delta, h3c = true))
        assertEquals(listOf(0, 7), p.external.map { it.slot })
        assertEquals("TPU", p.externalSpool(248)?.type)
        assertEquals("ABS", p.externalSpool(255)?.type)
        assertEquals("Tool 8 external input", p.externalTitle(7))
    }

    @Test fun emptyInputsKeepTheirUnitWithoutClaimingAnExternalSpool() {
        val delta = json.parseToJsonElement("""
            {"print":{"msg":1,"device":{"nozzle":{"info":[{"addr_id":2,"snow":65023},{"addr_id":3,"snow":64767}]}}}}
        """).jsonObject
        val p = h3cPrinter(mergeReport(h3cStatus(), delta, h3c = true))
        assertTrue(p.printTools.take(4).filter { it.number != 2 }.all { !it.external && it.input == "Empty" })
        assertNull(p.activeSpool())
    }

    @Test fun homeAssistantCannotStartAProjectWithRackMapping() = runBlocking {
        val ha = object : HaBackend by FakeHomeAssistant() {
            override suspend fun post(path: String, body: String): String = error("Unexpected print request")
        }
        val error = assertFailsWith<ApiException> {
            ha.startPrint(h3cPrinter(), "cache/model.3mf", 1, listOf(8195), false, true, false)
        }
        assertEquals(H3C_PRINT_BLOCK, error.message)
    }

    @Test fun legacySpoolCommandsCannotAddressTheToolRack() = runBlocking {
        val printer = DirectPrinter(LanConfig("192.0.2.5", "32XTEST00000000", "", "H3C"), true,
            { error("No printer connection expected") })
        try {
            for (op in listOf("load_filament", "set_filament", "unload_filament", "print_project_file",
                    "ams_user_setting", "start_filament_drying", "stop_filament_drying", "select_extruder")) {
                val error = assertFailsWith<ApiException> { printer.post("/api/services/bambu_lab/$op", "{}") }
                assertTrue(error.message.orEmpty().contains("PrintTool"))
            }
        } finally { printer.stop() }
    }
}
