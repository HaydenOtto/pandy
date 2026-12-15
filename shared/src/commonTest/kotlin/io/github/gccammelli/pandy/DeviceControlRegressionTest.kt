package io.github.gccammelli.pandy

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Device Control: the heatbed target while printing, and the AMS slots on the printer picture. */
class DeviceControlRegressionTest {
    private val config = LanConfig("192.0.2.1", "TEST123", "test-code", "X1C")

    private class Link(val report: String) : LanLink {
        val sent = mutableListOf<JsonObject>()
        override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { onConnected(); onMessage(report); awaitCancellation() }
        override fun publish(payload: String) { sent += json.parseToJsonElement(payload).jsonObject }
        override fun close() {}
    }

    private fun printing(fun_: String?) =
        """{"print":{"command":"push_status","gcode_state":"RUNNING","mc_percent":40,"bed_temper":70,"bed_target_temper":70${fun_?.let { ",\"fun\":\"$it\"" } ?: ""}}}"""

    private suspend fun DirectPrinter.bedId(): String {
        val rows = ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") })).single()!!.jsonArray
        return rows.first { it.jsonObject.s("translation_key") == "target_bed_temperature" }.jsonObject.s("entity_id")!!
    }

    private suspend fun DirectPrinter.setBed(celsius: Int, known: String? = null): String {
        val id = known ?: bedId()
        return post("/api/services/number/set_value", buildJsonObject { put("entity_id", id); put("value", "$celsius") }.toString())
    }

    // Developer Mode on (bit 29 clear), as the existing Developer Mode test builds it.
    private val devMode = (0x3EC1AFFF9CFFL and 0x20000000L.inv())
    private val bedCapable = (devMode or (1L shl 39)).toString(16)
    private val legacy = (devMode and (1L shl 39).inv()).toString(16)

    @Test fun firmwareThatAdvertisesMqttBedControlGetsSetBedTempWhilePrinting() = runBlocking<Unit> {
        val link = Link(printing(bedCapable))
        val printer = DirectPrinter(config, true, { link })
        try {
            printer.setBed(75)
            val cmd = link.sent.last().o("print")!!
            assertEquals("set_bed_temp", cmd.s("command"))
            assertEquals(75, cmd["temp"]!!.jsonPrimitive.int)
            assertTrue(cmd.s("sequence_id")!!.isNotEmpty())
            assertNull(cmd["param"], "no raw G-code alongside the command")
            printer.setBed(0) // "Off" mid-print is a target like any other
            assertEquals(0, link.sent.last().o("print")!!["temp"]!!.jsonPrimitive.int)
        } finally { printer.stop() }
    }

    @Test fun olderFirmwareKeepsTheM140GcodeLine() = runBlocking<Unit> {
        for (fun_ in listOf(legacy, null, "not hex")) {
            val link = Link(printing(fun_))
            val printer = DirectPrinter(config, true, { link })
            try {
                printer.setBed(65)
                val cmd = link.sent.last().o("print")!!
                assertEquals("gcode_line", cmd.s("command"), "fun=$fun_")
                assertEquals("M140 S65\n", cmd.s("param"), "fun=$fun_")
            } finally { printer.stop() }
        }
    }

    @Test fun nozzleTargetsAreUnchangedByTheBedCapability() = runBlocking<Unit> {
        val link = Link(printing(bedCapable))
        val printer = DirectPrinter(config, true, { link })
        try {
            val rows = printer.ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") })).single()!!.jsonArray
            val id = rows.first { it.jsonObject.s("translation_key") == "target_nozzle_temperature" }.jsonObject.s("entity_id")!!
            printer.post("/api/services/number/set_value", buildJsonObject { put("entity_id", id); put("value", "230") }.toString())
            assertEquals("M104 S230\n", link.sent.last().o("print")!!.s("param"))
        } finally { printer.stop() }
    }

    @Test fun signedOnlyPrintersStillRefuseTheBedEvenWithTheCapability() = runBlocking<Unit> {
        val link = Link(printing((devMode or 0x20000000L or (1L shl 39)).toString(16)))
        val printer = DirectPrinter(config, true, { link })
        try {
            val id = printer.bedId()
            val before = link.sent.size
            assertFailsWith<ApiException> { printer.setBed(80, id) }
            assertEquals(before, link.sent.size, "nothing is published to a printer that only takes signed commands")
        } finally { printer.stop() }
    }

    @Test fun capabilityBitsReadSixtyFourBitValues() {
        assertEquals(true, hexFlag("8000000000000000", 63))
        assertEquals(false, hexFlag("8000000000000000", 39))
        assertEquals(true, hexFlag("0x8000008020000000", FUN_MQTT_BED_TEMP))
        assertEquals(true, hexFlag("FFFFFFFFFFFFFFFF", FUN_SIGNED_COMMANDS))
        assertEquals(true, hexFlag(" 20000000 ", FUN_SIGNED_COMMANDS))
        assertEquals(false, hexFlag("20011A30F9CFF", FUN_MQTT_BED_TEMP)) // an X1C report without it
        assertNull(hexFlag("", 0)); assertNull(hexFlag("xyz", 0)); assertNull(hexFlag("1FFFFFFFFFFFFFFFF", 0)) // over 64 bits
    }

    @Test fun aSixtyFourBitFunWithDeveloperModeOffStillBlocksControls() = runBlocking<Unit> {
        // The top bit set used to make the value unreadable, so controls were wrongly treated as allowed.
        val link = Link(printing("8000000020000000"))
        val printer = DirectPrinter(config, true, { link })
        try {
            assertFailsWith<ApiException> { printer.setBed(60) }
            val rows = lanEntities(config, json.parseToJsonElement(printing("8000000020000000")).jsonObject, true)
            assertEquals("off", rows.first { it.first.key == "developer_lan_mode" }.second.state)
        } finally { printer.stop() }
    }

    @Test fun multiBitCapabilityFieldsReadSixtyFourBitValues() {
        assertEquals(3, hexBits("8000000000006000", 13, 2))
        assertEquals(1, hexBits("0x100000", 20, 2))
        assertEquals(0, hexBits("8000000000000000", 20, 2))
        assertEquals(null, hexBits("not hex", 0, 2))
    }

    @Test fun anUntouchedDeviceNameSaveDoesNotPinTheAnnouncedName() {
        assertFalse(io.github.gccammelli.pandy.ui.renameChangesName(false, " X1 ", "X1")) // HA can report surrounding spaces
        assertFalse(io.github.gccammelli.pandy.ui.renameChangesName(false, "X1", "X1"))
        assertTrue(io.github.gccammelli.pandy.ui.renameChangesName(false, "X1", "Workshop"))
        assertTrue(io.github.gccammelli.pandy.ui.renameChangesName(true, "Workshop", "Workshop")) // a Pandy name is kept
    }

    // ---------- AMS slots on the printer picture ----------

    private fun amsPrinter(vararg trays: Pair<Int, String?>): Printer {
        val ams = AmsInfo("ams", 1, "AMS", emptyMap(), trays.associate { (slot, _) -> slot to "sensor.tray_$slot" })
        val info = PrinterInfo("printer", "serial", "X1", "X1C", null, emptyMap(), listOf(ams), emptyList())
        return Printer(info, trays.mapNotNull { (slot, attrs) -> attrs?.let { "sensor.tray_$slot" to Entity("sensor.tray_$slot", "PLA", json.parseToJsonElement(it).jsonObject) } }.toMap())
    }

    @Test fun eachSlotShowsItsFilamentColourOrItsEmptyOrUnknownState() {
        val p = amsPrinter(
            1 to """{"type":"PLA","color":"#FF0000FF"}""",
            2 to """{"type":"","empty":"true"}""",
            3 to """{"type":"","color":"#00000000"}""", // a spool the AMS can't identify
            4 to null                                    // no tray state yet
        )
        assertEquals(listOf(AmsSlotArt.Loaded(0xFFFF0000), AmsSlotArt.Empty, AmsSlotArt.Unknown, AmsSlotArt.Unknown), p.amsSlotArt())
    }

    @Test fun anUnprofiledSpoolIsUnknownNotItsReportedColour() {
        // The integration reports a spool that is present but not set up as type "?".
        val slots = amsPrinter(1 to """{"type":"?","color":"#FF00FFFF"}""").amsSlotArt()
        assertEquals(AmsSlotArt.Unknown, slots[0])
    }

    @Test fun aWhiteSpoolIsLoadedWhiteNotThePlaceholder() {
        val slots = amsPrinter(1 to """{"type":"PLA","color":"#FFFFFFFF"}""", 2 to """{"type":"PETG","color":"#000000FF"}""").amsSlotArt()
        assertEquals(AmsSlotArt.Loaded(0xFFFFFFFF), slots[0])
        assertEquals(AmsSlotArt.Loaded(0xFF000000), slots[1])
        assertEquals(AmsSlotArt.Unknown, slots[2]) // trays 3 and 4 aren't in Home Assistant
        assertEquals(4, slots.size)
    }

    @Test fun anEmptyStateWinsOverAStaleColour() {
        // The integration can keep the last colour after the spool is pulled.
        val slots = amsPrinter(1 to """{"type":"PLA","color":"#00FF00FF","empty":"true"}""").amsSlotArt()
        assertEquals(AmsSlotArt.Empty, slots[0])
        val byState = Printer(amsPrinter().info.copy(ams = listOf(AmsInfo("ams", 1, "AMS", emptyMap(), mapOf(1 to "sensor.tray_1")))),
            mapOf("sensor.tray_1" to Entity("sensor.tray_1", "Empty", json.parseToJsonElement("""{"type":"PLA","color":"#00FF00FF"}""").jsonObject)))
        assertEquals(AmsSlotArt.Empty, byState.amsSlotArt()[0])
    }

    @Test fun onlyTheFirstAmsIsPictured() {
        val first = AmsInfo("a", 1, "AMS", emptyMap(), mapOf(1 to "sensor.a1"))
        val second = AmsInfo("b", 2, "AMS", emptyMap(), mapOf(1 to "sensor.b1"))
        val p = Printer(PrinterInfo("printer", "serial", "X1", "X1C", null, emptyMap(), listOf(first, second), emptyList()), mapOf(
            "sensor.a1" to Entity("sensor.a1", "PLA", json.parseToJsonElement("""{"type":"PLA","color":"#0000FFFF"}""").jsonObject),
            "sensor.b1" to Entity("sensor.b1", "PLA", json.parseToJsonElement("""{"type":"PLA","color":"#FF0000FF"}""").jsonObject)))
        assertEquals(AmsSlotArt.Loaded(0xFF0000FF), p.amsSlotArt()[0])
    }

    @Test fun aSingleSlotAmsHtPicturesOneSlotNotFour() {
        val ht = AmsInfo("ht", 128, "AMS HT", emptyMap(), mapOf(1 to "sensor.ht1"), protocolId = 128)
        val p = Printer(PrinterInfo("printer", "serial", "X1", "X1C", null, emptyMap(), listOf(ht), emptyList()), mapOf(
            "sensor.ht1" to Entity("sensor.ht1", "PLA", json.parseToJsonElement("""{"type":"PLA","color":"#0000FFFF"}""").jsonObject)))
        assertEquals(listOf<AmsSlotArt>(AmsSlotArt.Loaded(0xFF0000FF)), p.amsSlotArt())
    }

    @Test fun noAmsMeansNoSlots() {
        val p = Printer(PrinterInfo("printer", "serial", "P1S", "P1S", null, emptyMap(), emptyList(), emptyList()), emptyMap())
        assertTrue(p.amsSlotArt().isEmpty())
        assertFalse(p.info.ams.isNotEmpty())
    }
}
