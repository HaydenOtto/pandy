package io.github.gccammelli.pandy

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Direct mode with Home Assistant as fallback: after a fall back, the app holds Home Assistant's entity IDs, so its
 * commands must keep going to Home Assistant until the registry is re-read from the printer. They used to go back to
 * the printer after the retry time, which knew none of those IDs and silently dropped bed and nozzle targets.
 */
class FallbackEntityIdsTest {
    /** The retry clock, moved by hand so no test depends on how long a step takes. */
    private var clockMs = 1_000_000L
    private val clock = { clockMs }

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
        val both = PreferPrimaryBackend(primary, ha, retryMs = 100, clock = clock)
        val subscribe = buildJsonObject { put("type", "subscribe_entities") }
        try {
            assertTrue(runCatching { both.stream(subscribe) {} }.isFailure) // the direct stream drops: fall back
            assertFalse(both.usingPrimary)
            val haBed = both.printers().single().ids["number.target_bed_temperature"]!! // Repo re-reads the registry
            both.setNumber(haBed, 60.0)
            assertEquals(1, haPosts.size)
            clockMs += 150 // the retry time passes while Home Assistant's session is still live
            both.setNumber(haBed, 65.0)
            assertEquals(2, haPosts.size, "still Home Assistant's IDs, so still Home Assistant")
            assertTrue(link.sent.none { it.o("print")?.s("param")?.startsWith("M140") == true })
            withTimeout(5_000) { both.stream(subscribe) {} } // the fallback session ends so the printer gets another try
            both.setNumber(haBed, 66.0) // before the registry is re-read the app still holds Home Assistant's IDs
            assertEquals(3, haPosts.size)
            assertFalse(both.usingPrimary)
            val directBed = both.printers().single().ids["number.target_bed_temperature"]!! // registry re-read from the printer
            both.setNumber(directBed, 70.0)
            assertTrue(both.usingPrimary)
            assertEquals("M140 S70\n", link.sent.last().o("print")!!.s("param"))
            assertEquals(3, haPosts.size)
        } finally { direct.stop() }
    }

    @Test fun theFallbackSessionEndsOnTimeWhileItsStreamIsLive() = runBlocking<Unit> {
        val link = Link("""{"print":{"command":"push_status","gcode_state":"IDLE"}}""")
        val direct = DirectPrinter(LanConfig("192.0.2.1", "TEST123", "test-code", "X1C"), true, { link })
        val down = object : HaBackend by direct { override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) = throw ApiException("dropped") }
        val endless = object : HaBackend by FakeHomeAssistant() { override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) = awaitCancellation() }
        val both = PreferPrimaryBackend(down, endless, retryMs = 200, clock = clock)
        try {
            runCatching { both.stream(buildJsonObject { put("type", "subscribe_entities") }) {} }
            withTimeout(5_000) { both.stream(buildJsonObject { put("type", "subscribe_entities") }) {} } // returns at the retry time
            assertFalse(both.usingPrimary) // until the next registry read
        } finally { direct.stop() }
    }

    @Test fun aDeadFallbackStillHandsBackToThePrinterAtTheNextRegistryRead() = runBlocking<Unit> {
        val link = Link("""{"print":{"command":"push_status","gcode_state":"IDLE","bed_target_temper":0}}""")
        val direct = DirectPrinter(LanConfig("192.0.2.1", "TEST123", "test-code", "X1C"), true, { link })
        var dropOnce = true
        val primary = object : HaBackend by direct {
            override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) {
                if (dropOnce) { dropOnce = false; throw ApiException("dropped") }
                direct.stream(subscribe, onEvent)
            }
        }
        val dead = object : HaBackend by FakeHomeAssistant() {
            override suspend fun ws(commands: List<JsonObject>) = throw ApiException("Home Assistant is down")
        }
        val both = PreferPrimaryBackend(primary, dead, retryMs = 100, clock = clock)
        try {
            runCatching { both.stream(buildJsonObject { put("type", "subscribe_entities") }) {} }
            assertTrue(runCatching { both.printers() }.isFailure) // Repo's retry hits the dead fallback
            clockMs += 150
            val bed = both.printers().single().ids["number.target_bed_temperature"]!! // retry time passed: the printer
            assertTrue(both.usingPrimary)
            both.setNumber(bed, 40.0)
            assertEquals("M140 S40\n", link.sent.last().o("print")!!.s("param"))
        } finally { direct.stop() }
    }

    @Test fun commandsDuringThePrintersRegistryReadStillGoToTheFallback() = runBlocking<Unit> {
        val link = Link("""{"print":{"command":"push_status","gcode_state":"IDLE","bed_target_temper":0}}""")
        val direct = DirectPrinter(LanConfig("192.0.2.1", "TEST123", "test-code", "X1C"), true, { link })
        var dropOnce = true
        val answering = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reading = kotlinx.coroutines.CompletableDeferred<Unit>()
        val primary = object : HaBackend by direct {
            override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) {
                if (dropOnce) { dropOnce = false; throw ApiException("dropped") }
                direct.stream(subscribe, onEvent)
            }
            override suspend fun ws(commands: List<JsonObject>): List<kotlinx.serialization.json.JsonElement?> {
                reading.complete(Unit); answering.await(); return direct.ws(commands)
            }
        }
        val haPosts = mutableListOf<String>()
        val fake = FakeHomeAssistant()
        val ha = object : HaBackend by fake { override suspend fun post(path: String, body: String): String { haPosts += body; return fake.post(path, body) } }
        val both = PreferPrimaryBackend(primary, ha, retryMs = 50, clock = clock)
        try {
            runCatching { both.stream(buildJsonObject { put("type", "subscribe_entities") }) {} }
            val haBed = fake.printers().single().ids["number.target_bed_temperature"]!!
            clockMs += 80
            val read = async { both.printers() }
            reading.await() // the printer is being asked for its registry
            both.setNumber(haBed, 50.0)
            assertEquals(1, haPosts.size, "the app still holds Home Assistant's IDs")
            assertFalse(both.usingPrimary)
            answering.complete(Unit)
            read.await()
            assertTrue(both.usingPrimary)
        } finally { answering.complete(Unit); direct.stop() }
    }

    @Test fun thePrinterIsTakenBackOnlyOnceItsNewConnectionHasReported() = runBlocking<Unit> {
        var reports = true
        val first = Link("""{"print":{"command":"push_status","gcode_state":"IDLE"}}""")
        val silent = object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { onConnected(); awaitCancellation() }
            override fun publish(payload: String) {}
            override fun close() {}
        }
        val direct = DirectPrinter(LanConfig("192.0.2.1", "TEST123", "test-code", "X1C"), true, { if (reports) first else silent })
        try {
            direct.printers() // connected and reported once
            assertTrue(direct.ready)
            direct.stop()
            assertFalse(direct.ready, "a stopped printer's old report doesn't count")
            reports = false // the next connection comes up but never reports
            val both = PreferPrimaryBackend(direct, FakeHomeAssistant(), retryMs = 100, clock = clock)
            // A command fails on the stopped connection (stop() drops the link at once): fall back.
            assertEquals("Not connected to the printer", runCatching { both.post("/api/services/light/turn_on", "{}") }.exceptionOrNull()?.message)
            assertFalse(both.usingPrimary)
            clockMs += 150
            assertNull(withTimeoutOrNull(500) { both.printers() }) // the new connection never reports
            assertFalse(direct.ready)
            assertFalse(both.usingPrimary, "no report from the new connection: stay on Home Assistant")
        } finally { direct.stop() }
    }

    @Test fun aCommandForAnotherDeviceIsNeverSentToThePrinter() = runBlocking<Unit> {
        val link = Link("""{"print":{"command":"push_status","gcode_state":"IDLE"}}""")
        val direct = DirectPrinter(LanConfig("192.0.2.1", "TEST123", "test-code", "X1C"), true, { link })
        try {
            val own = direct.printers().single()
            val before = link.sent.size
            val e = runCatching { direct.post("/api/services/bambu_lab/move_axis", buildJsonObject { put("device_id", "ha-device-of-another-printer"); put("axis", "X"); put("distance", 10) }.toString()) }.exceptionOrNull()
            assertEquals(DirectPrinter.UNKNOWN_CONTROL, e?.message)
            assertEquals(before, link.sent.size)
            direct.post("/api/services/bambu_lab/move_axis", buildJsonObject { put("device_id", own.haId); put("axis", "X"); put("distance", 10) }.toString())
            assertEquals(before + 1, link.sent.size) // its own device still works
        } finally { direct.stop() }
    }

    @Test fun theSwitchBackWaitsForARegistryReadThatThePrinterAnswersWhileReady() = runBlocking<Unit> {
        var wsFails = false
        var isReady = true
        var primaryWs = 0
        val fake = FakeHomeAssistant()
        val primary = object : HaBackend by fake {
            override val ready get() = isReady
            override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) = throw ApiException("dropped")
            override suspend fun ws(commands: List<JsonObject>): List<kotlinx.serialization.json.JsonElement?> {
                primaryWs++; if (wsFails) throw ApiException("no answer"); return fake.ws(commands)
            }
        }
        val both = PreferPrimaryBackend(primary, FakeHomeAssistant(), retryMs = 100, clock = clock)
        val registry = listOf(buildJsonObject { put("type", "config/entity_registry/list") })
        runCatching { both.stream(buildJsonObject { put("type", "subscribe_entities") }) {} }
        assertFalse(both.usingPrimary)
        both.ws(registry); assertEquals(0, primaryWs) // before the retry time: the fallback
        clockMs += 150
        both.ws(listOf(buildJsonObject { put("type", "config/device_registry/list") })) // not the entity registry: no new session
        assertEquals(0, primaryWs); assertFalse(both.usingPrimary)
        wsFails = true
        both.ws(registry) // the printer doesn't answer: the fallback answers, and the next try is a retry time away
        assertEquals(1, primaryWs); assertFalse(both.usingPrimary)
        wsFails = false
        both.ws(registry); assertEquals(1, primaryWs) // not due again yet
        clockMs += 150
        isReady = false
        both.ws(registry) // it answers, but its connection hasn't reported yet
        assertEquals(2, primaryWs); assertFalse(both.usingPrimary)
        clockMs += 150
        isReady = true
        both.ws(registry)
        assertEquals(3, primaryWs); assertTrue(both.usingPrimary)
    }

    @Test fun lightAndSpeedForAnotherPrintersEntityAreRefused() = runBlocking<Unit> {
        val link = Link("""{"print":{"command":"push_status","gcode_state":"IDLE"}}""")
        val direct = DirectPrinter(LanConfig("192.0.2.1", "TEST123", "test-code", "X1C"), true, { link })
        try {
            val own = direct.printers().single()
            val before = link.sent.size
            for ((service, id) in listOf("light/turn_on" to "light.x1c_other_chamber_light", "select/select_option" to "select.x1c_other_printing_speed")) {
                val e = runCatching { direct.post("/api/services/$service", buildJsonObject { put("entity_id", id); put("option", "sport") }.toString()) }.exceptionOrNull()
                assertEquals(DirectPrinter.UNKNOWN_CONTROL, e?.message, service)
            }
            assertEquals(before, link.sent.size)
            direct.post("/api/services/light/turn_on", buildJsonObject { put("entity_id", own.ids["light.chamber_light"]!!) }.toString())
            assertEquals(before + 1, link.sent.size)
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
