package io.github.gccammelli.pandy

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Direct mode with Home Assistant as fallback: after a fall back, the app holds Home Assistant's entity IDs, so its
 * commands must keep going to Home Assistant until the registry is re-read from the printer. They used to go back to
 * the printer after the retry time, which knew none of those IDs and silently dropped bed and nozzle targets.
 */
class FallbackEntityIdsTest {
    private class Link(val report: String) : LanLink {
        val sent = mutableListOf<JsonObject>()
        override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { onConnected(); onMessage(report); awaitCancellation() }
        override fun publish(payload: String) { sent += json.parseToJsonElement(payload).jsonObject }
        override fun close() {}
    }

    @Test fun temperatureTargetsReachTheBackendWhoseEntityIdsTheAppHolds() = runBlocking<Unit> {
        val link = Link("""{"print":{"command":"push_status","gcode_state":"IDLE","bed_target_temper":0,"nozzle_target_temper":0}}""")
        val direct = DirectPrinter(LanConfig("192.0.2.1", "TEST123", "test-code", "X1C"), true, { link })
        var dropOnce = true
        val primary = object : HaBackend by direct {
            override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) {
                if (dropOnce) { dropOnce = false; throw ApiException("The direct printer connection dropped") }
                direct.stream(subscribe, onEvent)
            }
        }
        val haPosts = mutableListOf<String>()
        val fake = FakeHomeAssistant()
        val ha = object : HaBackend by fake {
            override suspend fun post(path: String, body: String): String { haPosts += body; return fake.post(path, body) }
        }
        val both = PreferPrimaryBackend(primary, ha, retryMs = 100)
        val subscribe = buildJsonObject { put("type", "subscribe_entities") }
        try {
            assertTrue(runCatching { both.stream(subscribe) {} }.isFailure) // the direct stream drops: fall back
            assertFalse(both.usingPrimary)
            val haBed = both.printers().single().ids["number.target_bed_temperature"]!! // Repo re-reads the registry
            both.setNumber(haBed, 60.0)
            assertEquals(1, haPosts.size)
            delay(150) // the retry time passes while Home Assistant's session is still live
            both.setNumber(haBed, 65.0)
            assertEquals(2, haPosts.size, "still Home Assistant's IDs, so still Home Assistant")
            assertTrue(link.sent.none { it.o("print")?.s("param")?.startsWith("M140") == true })
            withTimeout(5_000) { both.stream(subscribe) {} } // the fallback session ends so the printer gets another try
            assertTrue(both.usingPrimary)
            val directBed = both.printers().single().ids["number.target_bed_temperature"]!! // registry re-read from the printer
            both.setNumber(directBed, 70.0)
            assertEquals("M140 S70\n", link.sent.last().o("print")!!.s("param"))
            assertEquals(2, haPosts.size)
        } finally { direct.stop() }
    }

    @Test fun aControlThePrinterDoesNotKnowIsAnErrorThatDoesNotFallBack() = runBlocking<Unit> {
        val link = Link("""{"print":{"command":"push_status","gcode_state":"IDLE"}}""")
        val direct = DirectPrinter(LanConfig("192.0.2.1", "TEST123", "test-code", "X1C"), true, { link })
        val both = PreferPrimaryBackend(direct, FakeHomeAssistant())
        try {
            both.printers()
            val e = runCatching { both.setNumber("number.x1c_other_target_bed_temperature", 60.0) }.exceptionOrNull()
            assertEquals(DirectPrinter.UNKNOWN_CONTROL, e?.message)
            assertTrue(both.usingPrimary, "a request the printer can't map says nothing about the connection")
        } finally { direct.stop() }
    }
}
