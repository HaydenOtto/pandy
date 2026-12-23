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
        val p = h3cPrinter(mergeReport(h3cStatus(), update))
        assertEquals(9, p.printTools.size)
        assertEquals(9, p.printTools.single { it.mounted }.number)
        assertEquals("Tool 9", p.activeSpool()?.first)
        assertTrue(p.ams.single().second[6]!!.empty)
        assertEquals(listOf(0, 23), p.rackZones(p.ams.single().first).map { it.minutes })
    }

    @Test fun virtualInputsKeepTheirOwnToolNumberWithoutPhantomEmptyHolders() {
        val delta = json.parseToJsonElement("""
            {"print":{"msg":1,"vir_slot":[{"id":"248","tray_type":"TPU"},{"id":"255","tray_type":"ABS"}]}}
        """).jsonObject
        val p = h3cPrinter(mergeReport(h3cStatus(), delta))
        assertEquals(listOf(0, 7), p.external.map { it.slot })
        assertEquals("TPU", p.externalSpool(248)?.type)
        assertEquals("ABS", p.externalSpool(255)?.type)
        assertEquals("Tool 8 external input", p.externalTitle(7))
    }

    @Test fun legacySpoolCommandsCannotAddressTheToolRack() = runBlocking {
        val printer = DirectPrinter(LanConfig("192.0.2.5", "32XTEST00000000", "", "H3C"), true,
            { error("No printer connection expected") })
        try {
            for (op in listOf("load_filament", "set_filament", "unload_filament", "print_project_file")) {
                val error = assertFailsWith<ApiException> { printer.post("/api/services/bambu_lab/$op", "{}") }
                assertTrue(error.message.orEmpty().contains("PrintTool"))
            }
        } finally { printer.stop() }
    }
}
