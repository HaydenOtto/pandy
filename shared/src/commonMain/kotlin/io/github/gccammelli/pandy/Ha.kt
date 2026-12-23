package io.github.gccammelli.pandy

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/*
 * Bambu Lab printers through the user's Home Assistant, which runs the ha-bambulab integration
 * (github.com/greghesp/ha-bambulab) in LAN or cloud mode. Pandy never talks to the printer or to Bambu's cloud for
 * printer data; MakerWorld browsing is the only part that goes to Bambu (see MakerWorld.kt).
 */

const val INTEGRATION_URL = "https://github.com/greghesp/ha-bambulab"
const val REPO_URL = "https://github.com/gccammelli/pandy"
const val DONATE_URL = "https://buymeacoffee.com/cammelli"
/** A setup guide in Pandy's repository ("docs/slicer.md"). */
fun guide(path: String) = "$REPO_URL/blob/main/$path"

class ApiException(message: String) : Exception(message)

/** What the user sees when the printer takes commands only from Bambu's own apps (Developer Mode off). */
const val CONTROL_BLOCKED = "Your printer only takes commands from Bambu's own apps right now. Use Bambu Handy, or turn on LAN Only mode and Developer Mode on the printer to use Pandy."

/** Bambu Handy, for when the printer is in cloud mode: its Android package and its stores. */
const val HANDY_PACKAGE = "bbl.intl.bambulab.com"
const val HANDY_PLAY = "https://play.google.com/store/apps/details?id=bbl.intl.bambulab.com"
const val HANDY_APP_STORE = "https://apps.apple.com/app/bambu-handy/id1625671285"
class AuthException(message: String) : Exception(message)

val json = Json { ignoreUnknownKeys = true; isLenient = true }

fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
fun JsonObject.o(k: String): JsonObject? = this[k] as? JsonObject
fun JsonObject.a(k: String): JsonArray? = this[k] as? JsonArray
private val EMPTY = JsonObject(emptyMap())

/** Home Assistant's API: real HTTP, or [FakeHomeAssistant] for the demo. */
interface HaBackend {
    val base: String
    /** Whether this backend's connection can take commands now (a direct printer: connected and reporting). */
    val ready: Boolean get() = true
    suspend fun get(path: String): String
    suspend fun post(path: String, body: String): String
    /** Raw bytes (pictures through Home Assistant's image and camera proxies). */
    suspend fun bytes(path: String): ByteArray
    /** Websocket commands in one session. Returns each result. */
    suspend fun ws(commands: List<JsonObject>): List<JsonElement?>
    /**
     * Opens one websocket session, sends [subscribe] and hands every event message to [onEvent] until the connection
     * drops (then it returns or throws; the caller reconnects).
     */
    suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit)
}

class HaHttp(url: String, private val token: String) : HaBackend {
    override val base = url.trim().trimEnd('/').let { if ("://" in it) it else "http://$it" }
    private val http = HttpClient {
        install(HttpTimeout) { connectTimeoutMillis = 15_000; requestTimeoutMillis = 120_000; socketTimeoutMillis = 120_000 }
        install(WebSockets) { pingIntervalMillis = 20_000 }
        expectSuccess = false
    }.localOnlyCleartext()
    private val wsUrl get() = base.replaceFirst("http", "ws") + "/api/websocket"

    private suspend fun DefaultClientWebSocketSession.next() = json.parseToJsonElement((incoming.receive() as Frame.Text).readText()).jsonObject

    private suspend fun DefaultClientWebSocketSession.auth() {
        next() // auth_required
        send(Frame.Text(buildJsonObject { put("type", "auth"); put("access_token", token) }.toString()))
        if (next().s("type") != "auth_ok") throw AuthException("Home Assistant didn't accept the access token")
    }

    override suspend fun ws(commands: List<JsonObject>): List<JsonElement?> {
        val out = mutableListOf<JsonElement?>()
        http.webSocket(wsUrl) {
            auth()
            commands.forEachIndexed { i, c ->
                send(Frame.Text(JsonObject(c + ("id" to JsonPrimitive(i + 1))).toString()))
                var m: JsonObject
                do m = next() while (m.s("id") != "${i + 1}")
                if (m.s("success") != "true") throw ApiException(m.o("error")?.s("message") ?: "Home Assistant refused ${c.s("type")}")
                out += m["result"]
            }
        }
        return out
    }

    override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) {
        http.webSocket(wsUrl) {
            auth()
            send(Frame.Text(JsonObject(subscribe + ("id" to JsonPrimitive(1))).toString()))
            while (true) {
                val m = next()
                when (m.s("type")) {
                    "result" -> if (m.s("success") != "true") throw ApiException(m.o("error")?.s("message") ?: "Home Assistant refused the subscription")
                    "event" -> m.o("event")?.let(onEvent)
                }
            }
        }
    }

    override suspend fun get(path: String) = check(http.get(base + path) { header("Authorization", "Bearer $token") })
    override suspend fun post(path: String, body: String) = check(http.post(base + path) {
        header("Authorization", "Bearer $token"); contentType(ContentType.Application.Json); setBody(body)
    })

    override suspend fun bytes(path: String): ByteArray {
        val r = http.get(base + path) { header("Authorization", "Bearer $token") }
        if (r.status.value !in 200..299) { check(r) }
        return r.readRawBytes()
    }

    private suspend fun check(r: HttpResponse): String {
        val text = r.bodyAsText()
        when (r.status.value) {
            in 200..299 -> return text
            401, 403 -> throw AuthException("Home Assistant didn't accept the access token")
            else -> throw ApiException("Home Assistant: HTTP ${r.status.value} ${text.take(200)}")
        }
    }
}

/**
 * Prefers the local backend; when it fails, uses the remote one and tries the local one again after [retryMs], so one
 * dropped connection doesn't leave the app on Home Assistant (or offline, if that is unreachable) until restarted.
 *
 * The two backends name the printer's entities differently, and the app sends commands with the entity IDs of the
 * registry it last read. So the switch back happens only where a new session starts, at the next registry read: the
 * fallback's stream ends after [retryMs] so that read comes, and until it does every call keeps going to the fallback,
 * whose IDs the app still holds. A failing fallback (Home Assistant down too) reaches the same read through Repo's retry.
 */
internal class PreferPrimaryBackend(
    private val primary: HaBackend,
    private val fallback: HaBackend,
    private val retryMs: Long = 60_000,
    private val clock: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
) : HaBackend {
    @kotlin.concurrent.Volatile private var fellBackAt = 0L
    @kotlin.concurrent.Volatile private var onFallback = false
    internal val usingPrimary get() = !onFallback
    override val base get() = if (onFallback) fallback.base else primary.base

    private fun now() = clock()

    private fun useFallback() {
        fellBackAt = now() // before the flag, so whoever sees the flag sees this fall back's time
        onFallback = true
        stopPrimary()
    }

    private fun stopPrimary() = (primary as? DirectPrinter)?.stop()

    private suspend fun <T> read(block: suspend HaBackend.() -> T): T {
        if (onFallback) return fallback.block()
        return try {
            primary.block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (e.message == DirectPrinter.NEEDS_HA) fallback.block()
            else { useFallback(); fallback.block() }
        } catch (e: Exception) {
            useFallback(); fallback.block()
        }
    }

    override suspend fun get(path: String) = read { get(path) }
    override suspend fun bytes(path: String) = read { bytes(path) }
    override suspend fun ws(commands: List<JsonObject>): List<JsonElement?> {
        // Reading the entity registry starts a new session (Repo then streams and acts with these IDs): the one place
        // the primary gets its next try. The switch happens only once the primary has answered, so commands sent while
        // it is being asked still go to the fallback whose IDs the app holds.
        if (onFallback && now() - fellBackAt >= retryMs && commands.any { it.s("type") == "config/entity_registry/list" }) {
            val fromPrimary = try { primary.ws(commands) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            // Only a printer whose current connection has answered: a registry alone can come from before it stopped.
            if (fromPrimary != null && primary.ready) { onFallback = false; return fromPrimary }
            fellBackAt = now() // still down: the next try is another retry time away
            stopPrimary()
        }
        return read { ws(commands) }
    }

    override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) {
        if (onFallback) {
            // End the fallback session once the primary is due another try, so the caller re-reads the registry.
            val left = (retryMs - (now() - fellBackAt)).coerceAtLeast(0)
            if (left > 0) withTimeoutOrNull(left) { fallback.stream(subscribe, onEvent) }
            return
        }
        try {
            primary.stream(subscribe, onEvent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            useFallback()
            throw e // Repo retries so it can rebuild the registry with the fallback's entity IDs.
        }
    }

    override suspend fun post(path: String, body: String): String {
        if (onFallback) return fallback.post(path, body)
        return try {
            primary.post(path, body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (e.message == DirectPrinter.NEEDS_HA) fallback.post(path, body)
            // An entity or device the printer doesn't have says nothing about the connection: no fall back.
            else if (e.message == DirectPrinter.UNKNOWN_CONTROL) throw e
            else { useFallback(); throw e }
        } catch (e: Exception) {
            useFallback(); throw e // Retrying a printer command could send it twice.
        }
    }
}

// ---------- Model ----------

/**
 * Whether [file] (as the integration names what it fetched: "1307667-Lid_v2_2.gcode.gcode") is the job called [job]:
 * the same name, or the name as whole words of it. "lid" is not "solid bracket".
 */
internal fun namesJobFile(job: String, file: String): Boolean {
    val name = jobFileStem(job)
    val held = jobFileStem(file).replace(Regex("""^\d+-"""), "")
    return name.isNotEmpty() && (held == name || Regex("""(^|[ .-])""" + Regex.escape(name) + """($|[ .-])""").containsMatchIn(held))
}

/** A job or file name as people compare them: no folder, no 3MF or G-code ending, `_` as a space, lower case. */
internal fun jobFileStem(raw: String): String = raw.trim().substringAfterLast('/')
    .replace(Regex("""(?i)(\.gcode|\.3mf)+$"""), "").replace('_', ' ').trim().lowercase()

/** [changed]: when the state last changed (Unix seconds), where the source says so. */
class Entity(val id: String, val state: String, val attrs: JsonObject, val changed: Double? = null) {
    val num get() = state.toDoubleOrNull()
    val on get() = state == "on"
    val ok get() = state != "unavailable" && state != "unknown"
    /** Home Assistant converts values to its unit system; an imperial install, or a user who picked °F, reports Fahrenheit. */
    val fahrenheit get() = attrs.s("unit_of_measurement")?.lowercase() == "°f"
    /** A temperature entity's value as Celsius, which is what the printer and Pandy's screens work in. A Fahrenheit reading is whole degrees, so it is rounded back (82 °F is 28 °C, not 27.8 shown as 27). */
    val celsius get() = num?.let { if (fahrenheit) kotlin.math.round((it - 32) * 5 / 9) else it }
    /** A duration entity's value in minutes. Home Assistant shows durations in the unit the user (or the integration) picked: hours, seconds or days too. */
    val minutes get() = num?.let { v ->
        when (attrs.s("unit_of_measurement")?.lowercase()) { "h" -> v * 60; "s" -> v / 60; "d" -> v * 1440; else -> v }
    }
}

/**
 * Where each entity of a printer lives: "domain.translation_key" ("sensor.nozzle_temp", "switch.camera") → entity id.
 * The integration's translation keys are the same on every install; entity ids are not (users rename them).
 */
data class PrinterInfo(val haId: String, val serial: String, val name: String, val model: String, val firmware: String?,
                       val ids: Map<String, String>, val ams: List<AmsInfo>, val external: List<String>, val externalDevice: String? = null,
                       val externalDevices: List<String> = emptyList(),
                       /** The name given to the printer in Pandy (Settings › Device Name); it wins over the printer's own. */
                       val customName: String? = null)

/** One AMS: [trays] are the tray sensors' entity ids by slot (1–4, 1–9 for AMS 3H, one for AMS HT). */
data class AmsInfo(val haId: String, val index: Int, val model: String, val ids: Map<String, String>, val trays: Map<Int, String>, val protocolId: Int? = null)

/** A spool in an AMS slot or on the external holder, from the tray sensor's attributes. */
data class Spool(val entityId: String, val slot: Int, val name: String, val type: String, val color: Long, val colors: List<Long>,
                 val remain: Int, val active: Boolean, val empty: Boolean, val nozzleMin: Int?, val nozzleMax: Int?, val filamentId: String?,
                 /** A Bambu RFID-tagged spool: the AMS sets its filament itself, and editing it can upset the AMS. */
                 val rfid: Boolean = false, val externalId: Int? = null) {
    val known get() = !empty && type.isNotBlank()
}

fun spoolFrom(e: Entity, slot: Int): Spool {
    val a = e.attrs
    return Spool(e.id, slot, a.s("name") ?: e.state, a.s("type").orEmpty(), hexColor(a.s("color")),
        a.a("cols")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let(::hexColor) }.orEmpty(),
        a.s("remain")?.toIntOrNull() ?: -1, a.s("active") == "true", a.s("empty") == "true" || e.state == "Empty",
        a.s("nozzle_temp_min")?.toIntOrNull(), a.s("nozzle_temp_max")?.toIntOrNull(), a.s("filament_id"),
        rfid = a.s("tag_uid")?.any { it != '0' } == true, externalId = a.s("external_id")?.toIntOrNull())
}

/** "#RRGGBBAA" (the integration's format) or "#RRGGBB" → ARGB. Fully transparent spools show as light grey. */
fun hexColor(s: String?): Long {
    val h = s?.removePrefix("#") ?: return 0xFFDDDDDD
    val rgb = h.take(6).toLongOrNull(16) ?: return 0xFFDDDDDD
    val alpha = if (h.length >= 8) h.substring(6, 8).toLongOrNull(16) ?: 0xFF else 0xFF
    return if (alpha == 0L) 0xFFDDDDDD else (0xFF000000 or rgb)
}

private fun dryingKey(u: String?, eid: String): String? = when {
    (u ?: eid).let { it.contains("dry", ignoreCase = true) && it.contains("target", ignoreCase = true) } -> "drying_target_temp"
    (u ?: eid).let { it.contains("remain", ignoreCase = true) && it.contains("dry", ignoreCase = true) } -> "remaining_drying_time"
    (u ?: eid).endsWith("_drying") || (u ?: eid).contains("drying_status") -> "drying"
    else -> null
}

/** Finds the Bambu Lab printers, their AMS units and external spools in the device and entity registries. */
fun printersFrom(devs: JsonArray, ents: JsonArray): List<PrinterInfo> {
    val all = devs.map { it.jsonObject }.filter { d -> d.a("identifiers")?.any { (it.jsonArray[0] as JsonPrimitive).content == "bambu_lab" } == true }
    val byDevice = ents.map { it.jsonObject }.filter { it.s("platform") == "bambu_lab" && it.s("disabled_by") == null }.groupBy { it.s("device_id") }
    fun keyed(id: String?, serial: String? = null) = byDevice[id].orEmpty().mapNotNull { r ->
        val eid = r.s("entity_id") ?: return@mapNotNull null
        val u = r.s("unique_id")
        val key = r.s("translation_key")
            ?: dryingKey(u, eid)
            ?: (if (serial != null && u != null && u.startsWith("${serial}_", ignoreCase = true)) u.substring(serial.length + 1) else null)
            ?: u?.substringAfterLast('_')
            ?: return@mapNotNull null
        "${eid.substringBefore('.')}.$key" to eid
    }.toMap()
    val printers = all.filter { it.s("via_device_id") == null }
    return printers.map { p ->
        val children = all.filter { it.s("via_device_id") == p.s("id") }
        var nextHtId = 128
        val ams = children.filter { c -> byDevice[c.s("id")].orEmpty().any { it.s("translation_key") == "tray" || it.s("entity_id")?.contains("tray") == true } }.mapIndexed { i, c ->
            val rows = byDevice.getValue(c.s("id")) // this device has tray entities (see the filter above)
            val trays = rows.filter { it.s("translation_key") == "tray" || it.s("entity_id")?.contains("tray") == true }.mapNotNull { r ->
                val n = Regex("""tray_(\d+)$""").find(r.s("unique_id").orEmpty())?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("""tray_(\d+)$""").find(r.s("entity_id").orEmpty())?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                n to r.s("entity_id")!!
            }.toMap()
            val protocolId = c.a("identifiers")!!.mapNotNull { id -> // every device here was chosen for having identifiers
                val value = id.jsonArray.getOrNull(1) as? JsonPrimitive
                Regex("""(?i)(?:^|_)ams_?(\d+)$""").find(value?.contentOrNull.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            }.firstOrNull()
            val rawModel = c.s("model") ?: "AMS"
            val hw = c.s("hw_version") ?: c.s("hw_ver") ?: ""
            val name = c.s("name_by_user") ?: c.s("name") ?: ""
            val hasDrying = rows.any { it.s("translation_key") == "drying" || it.s("unique_id")?.contains("drying") == true || it.s("entity_id")?.contains("drying") == true }
            val isHt = rawModel.contains("HT", true) || rawModel.contains("N3S", true) || hw.contains("N3S", true) || protocolId?.let { it >= 128 } == true
            val isAms2 = !isHt && (rawModel.contains("2 Pro", true) || rawModel.contains("N3F", true) || rawModel.contains("AMS 2", true) ||
                hw.contains("N3F", true) || name.contains("2 Pro", true) || hasDrying)
            val model = when {
                rawModel == "AMS 3H" -> rawModel
                isHt -> "AMS HT"
                isAms2 -> "AMS 2 Pro"
                else -> rawModel
            }
            val singleSlot = isHt
            if (protocolId != null && protocolId >= 128) nextHtId = maxOf(nextHtId, protocolId + 1)
            AmsInfo(c.s("id")!!, i + 1, model, keyed(c.s("id")), trays, protocolId ?: if (singleSlot) nextHtId++ else null)
        }
        val extChildren = children.filter { c -> byDevice[c.s("id")].orEmpty().any { it.s("translation_key") == "external_spool" } }
            .sortedBy { c ->
                val id = c.s("id").orEmpty()
                val name = c.s("name").orEmpty()
                val ident = c.a("identifiers")?.toString().orEmpty()
                if (id.endsWith("2") || name.endsWith("2") || ident.contains("ExternalSpool2", ignoreCase = true) || id.contains("ext2", ignoreCase = true)) 1 else 0
            }
        val extDev = extChildren.firstOrNull()?.s("id")
        val extDevices = extChildren.mapNotNull { it.s("id") }
        val toolInputs = byDevice[p.s("id")].orEmpty().filter { it.s("translation_key") == "external_spool" }
            .mapNotNull { it.s("entity_id") }.filter { "_tool_" in it }.sorted()
        val ext = toolInputs + extChildren.flatMap { c ->
            byDevice[c.s("id")].orEmpty()
                .filter { it.s("translation_key") == "external_spool" && it.s("entity_id")?.startsWith("binary_sensor.") != true }
                .mapNotNull { it.s("entity_id") }
        }.sortedBy { id -> if (id.contains("spool2", ignoreCase = true) || id.contains("spool_2", ignoreCase = true) || id.contains("external_2", ignoreCase = true) || id.contains("ext2", ignoreCase = true)) 1 else 0 }
        val serial = p.a("identifiers")!!.map { it.jsonArray }.first { (it[0] as JsonPrimitive).content == "bambu_lab" }[1].let { (it as JsonPrimitive).content }
        val model = if (modelName(p.s("model"), serial) == "H3C") "H3C" else p.s("model").orEmpty()
        PrinterInfo(p.s("id")!!, serial, p.s("name_by_user") ?: p.s("name") ?: serial, model, p.s("sw_version"), keyed(p.s("id"), serial), ams, ext, extDev, extDevices.ifEmpty { listOfNotNull(extDev) })
    }
}

/** A printer with its live entity states. */
class Printer(val info: PrinterInfo, private val states: Map<String, Entity>) {
    val serial get() = info.serial
    val model get() = info.model
    /** The entity for "domain.translation_key" ("sensor.nozzle_temp"). */
    operator fun get(key: String): Entity? = info.ids[key]?.let { states[it] }
    fun num(key: String) = get(key)?.num
    fun state(key: String) = get(key)?.state?.takeIf { it != "unavailable" && it != "unknown" }

    /**
     * The name given in Pandy, else the one the printer announces (or Home Assistant's), as Handy shows it. Over LAN
     * an X1 can announce only "<model>-<serial>" when its name was set in Bambu's cloud, so Pandy lets you set it.
     */
    val name get() = info.customName ?: state("sensor.printer_name") ?: info.name

    /** This printer under the name given in Pandy ([customName] null: its own name again). */
    fun renamed(customName: String?) = Printer(info.copy(customName = customName), states)
    val online get() = get("binary_sensor.online")?.on ?: false
    /**
     * The printer only takes commands signed by Bambu's apps (Developer Mode off), or Home Assistant's cloud connection
     * is blocked from controlling it: Pandy can watch but not control or print. Firmware without Developer Mode at all
     * (older than the P1S's 01.08.02.00, the X1's 01.08.50.32 or the A1's 01.05.00.00) reports developer_lan_mode "off"
     * yet takes unsigned commands; the integration's mqtt_encryption sensor says whether the firmware has the feature.
     */
    val controlBlocked get() = get("binary_sensor.developer_lan_mode")?.state == "off" && get("binary_sensor.mqtt_encryption")?.state != "off" ||
        get("binary_sensor.hybrid_mode_blocks_control")?.on == true
    /** "printing", "idle", "finish", "failed", "pause", "prepare", "offline"… (the integration's print_status). */
    val status get() = state("sensor.print_status") ?: if (online) "idle" else "offline"
    val printing get() = status in setOf("running", "printing", "pause", "prepare", "slicing")
    val paused get() = status == "pause"
    val progress get() = num("sensor.print_progress")?.toInt() ?: 0
    /** Minutes left. */
    val remaining get() = get("sensor.remaining_time")?.minutes
    val layer get() = num("sensor.current_layer")?.toInt()
    val layers get() = num("sensor.total_layers")?.toInt()
    val task get() = state("sensor.subtask_name")
    val gcodeFile get() = state("sensor.gcode_file")
    val stage get() = state("sensor.stage")
    val lightOn get() = get("light.chamber_light")?.on ?: false
    val speed get() = state("select.printing_speed") ?: state("sensor.speed_profile")
    val nozzle get() = get("sensor.nozzle_temp")?.celsius
    val nozzleTarget get() = get("sensor.target_nozzle_temp")?.celsius
    val isDualNozzle: Boolean get() = info.ids.containsKey("sensor.left_nozzle_temp") || info.ids.containsKey("sensor.right_nozzle_temp") || isDualNozzleModel(model)
    val leftNozzle: Double? get() = get("sensor.left_nozzle_temp")?.celsius ?: if (isDualNozzle && activeNozzle == "left") nozzle else null
    val leftNozzleTarget: Double? get() = get("sensor.left_target_nozzle_temp")?.celsius ?: if (isDualNozzle && activeNozzle == "left") nozzleTarget else null
    val rightNozzle: Double? get() = get("sensor.right_nozzle_temp")?.celsius ?: if (isDualNozzle && activeNozzle != "left") nozzle else null
    val rightNozzleTarget: Double? get() = get("sensor.right_target_nozzle_temp")?.celsius ?: if (isDualNozzle && activeNozzle != "left") nozzleTarget else null
    val activeNozzle: String? get() = state("sensor.active_nozzle") ?: if (isDualNozzle) "right" else null
    val bed get() = get("sensor.bed_temp")?.celsius
    val bedTarget get() = get("sensor.target_bed_temp")?.celsius
    val chamber get() = get("sensor.chamber_temp")?.celsius
    val chamberTarget get() = get("sensor.target_chamber_temp")?.celsius
    /**
     * A set temperature for the number entity behind [key], in the unit Home Assistant wants there: its set_value takes
     * the unit it displays, so an imperial install would otherwise heat to (and read back) a Fahrenheit number typed as Celsius.
     */
    fun setpoint(key: String, celsius: Int): Double = get(key)?.let { if (it.fahrenheit) celsius * 9 / 5.0 + 32 else null } ?: celsius.toDouble()
    val hasChamberHeater get() = info.ids.containsKey("number.target_chamber_temperature")
    val doorOpen get() = get("binary_sensor.door_open")?.on
    val camera get() = info.ids["camera.camera"]
    /**
     * The image path for [it]: its `entity_picture` only when that is an image-proxy path on the HA server itself. The
     * path is fetched with the HA bearer token, so anything else (`@host/…`, `//host/…`, an absolute URL) is ignored.
     */
    private fun imagePath(it: Entity): String {
        val picture = it.attrs.s("entity_picture")?.takeIf { p -> p.startsWith("/api/image_proxy/") && !p.contains("://") && !p.contains('@') && !p.contains("..") && !p.contains('\\') }
        return picture ?: "/api/image_proxy/${it.id}?v=${it.state}"
    }
    /**
     * Home Assistant's picture, weight, length and parts are another print's. The integration reads them from the job's
     * file and keeps the last ones when it can't fetch the new job's (a file sent from another tool, a busy printer): the
     * file it holds was fetched before this print began and isn't named after it.
     */
    val jobDataStale: Boolean get() {
        val fetched = get("sensor.gcode_file_downloaded")?.takeIf { it.ok } ?: return false
        val fetchedAt = fetched.changed ?: return false
        val began = state("sensor.start_time")?.let { runCatching { kotlin.time.Instant.parse(it).epochSeconds }.getOrNull() } ?: return false
        if (fetchedAt >= began - 60) return false
        val names = listOfNotNull(task, gcodeFile).map(::jobFileStem).filter { it.isNotEmpty() && !it.startsWith("plate ") }
        return names.isNotEmpty() && names.none { namesJobFile(it, fetched.state) }
    }
    val coverImage get() = (get("image.cover_image") ?: get("image.image"))?.takeIf { it.ok && it.state.isNotBlank() && !jobDataStale }?.let { imagePath(it) }
    val pickImage get() = get("image.pick_image")?.takeIf { it.ok && it.state.isNotBlank() && !jobDataStale }?.let { imagePath(it) }
    /** The plate seen from above, framed as [pickImage] (direct mode reads it from the job file). */
    val topImage get() = get("image.top_image")?.takeIf { it.ok && it.state.isNotBlank() && !jobDataStale }?.let { imagePath(it) }
    /** Objects on the plate: id → name (for Skip Parts). */
    val objects: Map<Int, String> get() = get("sensor.printable_objects")?.takeIf { !jobDataStale }?.attrs?.o("objects")
        ?.mapNotNull { (k, v) -> k.toIntOrNull()?.let { it to ((v as? JsonPrimitive)?.contentOrNull ?: "") } }?.toMap().orEmpty()
    val skipped: List<Int> get() = get("sensor.skipped_objects")?.attrs?.a("objects")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.toIntOrNull() }.orEmpty()
    val printWeight: Double? get() = if (jobDataStale) null else (num("sensor.print_weight") ?: num("sensor.weight"))?.takeIf { it > 0 } ?: get("sensor.printable_objects")?.attrs?.s("weight_g")?.toDoubleOrNull()
    val printLength: Double? get() = if (jobDataStale) null else (num("sensor.print_length") ?: num("sensor.length"))?.takeIf { it > 0 } ?: get("sensor.printable_objects")?.attrs?.s("length_m")?.toDoubleOrNull()
    val mesh: PreviewMesh? get() = (Repo.directPrinter ?: Repo.extras as? DirectPrinter ?: Repo.ha as? DirectPrinter)?.takeIf { it.config.serial == serial }?.currentMesh

    val ams: List<Pair<AmsInfo, List<Spool?>>> get() = info.ams.map { a ->
        val n = a.slotCount()
        a to (1..n).map { slot -> a.trays[slot]?.let { states[it] }?.let { spoolFrom(it, slot) } }
    }
    /** The external spools whose state has arrived. Each keeps its holder's place among the configured ones in [Spool.slot]
     *  (see [externalTray]), so the list index is not a tray: with Ext 1's state missing, Ext 2 is first here. */
    val external: List<Spool> get() = info.external.mapIndexedNotNull { i, id -> states[id]?.let {
        val tray = it.attrs.s("external_id")?.toIntOrNull()?.takeIf { id -> id in 247..255 }
        spoolFrom(it, if (tray != null) 255 - tray else i).takeIf { s -> tray == null || s.known }
    } }
    fun rackZones(a: AmsInfo) = a.ids["sensor.rack_zones"]?.let { states[it] }?.attrs?.a("zones")
        .orEmpty().filterIsInstance<JsonObject>().mapNotNull(::rackZone).sortedBy { it.dryer }
    fun amsNum(a: AmsInfo, key: String) = a.ids[key]?.let { states[it] }?.num
    /** An AMS unit's temperature in Celsius, whatever unit Home Assistant displays it in. */
    fun amsTemp(a: AmsInfo) = a.ids["sensor.ams_temp"]?.let { states[it] }?.celsius
    /** The nozzle an AMS is connected to on a dual-nozzle printer ("left", "right", or "track_switch"). */
    fun amsConnectedNozzle(a: AmsInfo): String? = a.ids["sensor.connected_nozzle"]?.let { states[it]?.state }
    /** A boolean setting exposed by an AMS; null means this firmware/integration did not report it. */
    fun amsFlag(a: AmsInfo, key: String): Boolean? = a.ids["switch.$key"]?.let { id -> states[id]?.flag }
    /** null when the printer reports no drying state (missing, unavailable or unknown): it must not be read as "not drying". */
    fun amsDryingState(a: AmsInfo): Boolean? = a.ids["binary_sensor.drying"]?.let { states[it] }?.takeIf { it.ok }?.on
    fun amsIsDrying(a: AmsInfo): Boolean = amsDryingState(a) == true
    fun amsDryingRemaining(a: AmsInfo): Double? = a.ids["sensor.remaining_drying_time"]?.let { states[it]?.num }
    fun amsDryingTargetTemp(a: AmsInfo): Double? = a.ids["sensor.drying_target_temp"]?.let { states[it]?.num }
    fun flag(key: String): Boolean? = get("switch.$key")?.flag
    fun flagAttribute(key: String, attribute: String): Boolean? = get("switch.$key")?.attrs?.s(attribute)?.let(::parseFlag)

    /** Fans as Handy names them → (fan entity, speed %). */
    val fans: List<Triple<String, String?, Int>> get() = listOfNotNull(
        Triple("Part", info.ids["fan.cooling_fan"], num("sensor.cooling_fan_speed")?.toInt() ?: 0),
        info.ids["fan.aux_fan"]?.let { Triple("Aux", it, num("sensor.aux_fan_speed")?.toInt() ?: 0) },
        info.ids["fan.chamber_fan"]?.let { Triple("Chamber", it, num("sensor.chamber_fan_speed")?.toInt() ?: 0) },
    )
    val fansOn get() = fans.count { it.third > 0 }

    /** Health Management System errors: (code, message) from the integration's attributes. */
    val hms: List<Pair<String, String>> get() {
        val a = get("binary_sensor.hms_errors")?.attrs ?: return emptyList()
        val n = a.s("Count")?.toIntOrNull() ?: 0
        return (1..n).mapNotNull { i -> a.s("$i-Error")?.let { (a.s("$i-Code") ?: "") to it } }
    }
    val printError get() = get("binary_sensor.print_error")?.let { if (it.on) it.attrs.s("error") ?: "Print error" else null }

    /** Every entity id of this printer (and its AMS and spools), to subscribe to. */
    val entityIds get() = info.ids.values + info.ams.flatMap { it.ids.values + it.trays.values } + info.external
}

private val Entity.flag: Boolean?
    get() = parseFlag(state)

private fun parseFlag(value: String?): Boolean? = when (value?.lowercase()) {
    "on", "true", "1", "enable", "enabled" -> true
    "off", "false", "0", "disable", "disabled" -> false
    else -> null
}

/** Applies one subscribe_entities event ("a" added, "c" changed, "r" removed) to [states]. */
fun applyEntityEvent(states: MutableMap<String, Entity>, ev: JsonObject) {
    ev.o("a")?.forEach { (id, v) ->
        val o = v.jsonObject
        states[id] = Entity(id, o.s("s") ?: "", o.o("a") ?: EMPTY, o.s("lc")?.toDoubleOrNull() ?: o.s("lu")?.toDoubleOrNull())
    }
    ev.o("c")?.forEach { (id, v) ->
        val old = states[id] ?: Entity(id, "", EMPTY)
        val plus = v.jsonObject.o("+")
        val minus = v.jsonObject.o("-")?.a("a")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty().toSet()
        val attrs = JsonObject(old.attrs.filterKeys { it !in minus } + (plus?.o("a") ?: EMPTY))
        // A new state comes with when it changed ("lc", or "lu" when both are the same moment); attributes alone leave it be.
        val changed = plus?.s("lc")?.toDoubleOrNull() ?: plus?.s("lu")?.toDoubleOrNull()?.takeIf { plus.s("s") != null } ?: old.changed
        states[id] = Entity(id, plus?.s("s") ?: old.state, attrs, changed)
    }
    ev.a("r")?.forEach { (it as? JsonPrimitive)?.contentOrNull?.let(states::remove) }
}

// ---------- Actions ----------

suspend fun HaBackend.call(domain: String, service: String, data: JsonObject) {
    post("/api/services/$domain/$service", data.toString())
}

suspend fun HaBackend.bambu(service: String, p: Printer, data: JsonObject = EMPTY) =
    call("bambu_lab", service, JsonObject(data + ("device_id" to JsonPrimitive(p.info.haId))))

/** Presses one of the printer's buttons ("pause", "resume", "stop"). */
suspend fun HaBackend.press(p: Printer, key: String) {
    val id = p.info.ids["button.$key"] ?: throw ApiException("${p.name} has no \"$key\" button in Home Assistant")
    call("button", "press", buildJsonObject { put("entity_id", id) })
}

suspend fun HaBackend.setNumber(id: String, value: Double) =
    call("number", "set_value", buildJsonObject { put("entity_id", id); put("value", value) })

/** Starts the printer's machine calibration; this command is available in direct LAN mode only. */
fun Printer.calibrate(option: Int, err: (String) -> Unit) = calibrate(option, nozzleOffset = (option and 16) != 0, err = err)

fun Printer.calibrate(option: Int, nozzleOffset: Boolean, err: (String) -> Unit) = Repo.act(err) {
    val finalOption = if (nozzleOffset) option or 16 else option
    bambu("calibration", this@calibrate, buildJsonObject {
        put("option", finalOption)
        if (nozzleOffset || (finalOption and 16) != 0) put("nozzle_offset", true)
    })
}

/** Enables one of the printer's XCam modules, when the printer reports it. */
/** Sets what a tray holds (direct mode and the demo); [color] is "RRGGBB". */
fun Printer.setFilament(s: Spool, f: FilamentPreset, color: String, err: (String) -> Unit) = Repo.act(err) {
    call("bambu_lab", "set_filament", buildJsonObject { put("entity_id", s.entityId); put("filament_id", f.id); put("color", color) })
}

fun Printer.setXcam(module: String, enabled: Boolean, printHalt: Boolean = false, err: (String) -> Unit) = Repo.act(err) {
    bambu("xcam_control_set", this@setXcam, buildJsonObject {
        put("module_name", module); put("control", enabled); put("enable", enabled); put("print_halt", printHalt)
    })
}

/** Changes one of the firmware print-option flags, such as automatic step-loss recovery. */
fun Printer.setPrintOption(option: String, enabled: Boolean, err: (String) -> Unit) = Repo.act(err) {
    bambu("print_option", this@setPrintOption, buildJsonObject {
        put(option, enabled)
        if (option == "auto_recovery") put("option", if (enabled) 1 else 0)
        if (option == "nozzle_blob_detect") put("nozzle_blob_detect_v2", if (enabled) 1 else 0)
    })
}

/** Changes the open-door warning/pause check firmware setting. */
fun Printer.setDoorCheck(enabled: Boolean, err: (String) -> Unit) = Repo.act(err) {
    bambu("set_door_stat", this@setDoorCheck, buildJsonObject {
        put("enable", enabled); put("config", if (enabled) 1 else 0)
    })
}

/** Toggles caching remote print files to internal/SD storage. */
fun Printer.setPrintCache(enabled: Boolean, err: (String) -> Unit) = Repo.act(err) {
    bambu("print_cache_set", this@setPrintCache, buildJsonObject {
        put("enable", enabled); put("config", enabled)
    })
}

/** Updates all three AMS read/remaining-filament preferences in one firmware command. */
fun Printer.setAmsSettings(amsId: Int, startup: Boolean, insertion: Boolean, remaining: Boolean, err: (String) -> Unit) = Repo.act(err) {
    bambu("ams_user_setting", this@setAmsSettings, buildJsonObject {
        put("ams_id", amsId); put("startup_read_option", startup); put("tray_read_option", insertion); put("calibrate_remain_flag", remaining)
    })
}

suspend fun HaBackend.startAmsDrying(p: Printer, a: AmsInfo, temp: Int, durationHours: Int, rotateTray: Boolean) {
    if (!a.supportsDrying()) throw ApiException("${a.model.ifBlank { "This AMS" }} cannot dry filament")
    val validTemp = temp.coerceIn(45, a.maxDryingTemp)
    val validDuration = durationHours.coerceIn(1, 24)
    val data = buildJsonObject {
        put("device_id", a.haId.ifBlank { p.info.haId })
        put("ams_id", a.amsId())
        put("temp", validTemp)
        put("duration", validDuration)
        put("rotate_tray", rotateTray)
    }
    call("bambu_lab", "start_filament_drying", data)
}

suspend fun HaBackend.stopAmsDrying(p: Printer, a: AmsInfo) {
    val data = buildJsonObject {
        put("device_id", a.haId.ifBlank { p.info.haId })
        put("ams_id", a.amsId())
    }
    call("bambu_lab", "stop_filament_drying", data)
}

fun Printer.startAmsDrying(a: AmsInfo, temp: Int, durationHours: Int, rotateTray: Boolean, err: (String) -> Unit) = Repo.act(err) {
    startAmsDrying(this@startAmsDrying, a, temp, durationHours, rotateTray)
}

fun Printer.stopAmsDrying(a: AmsInfo, err: (String) -> Unit) = Repo.act(err) {
    stopAmsDrying(this@stopAmsDrying, a)
}

/** An HLS address for a camera, from Home Assistant's own streaming (valid while it's being watched). */
suspend fun HaBackend.hlsUrl(cameraId: String): String {
    val r = ws(listOf(buildJsonObject { put("type", "camera/stream"); put("entity_id", cameraId); put("format", "hls") })).first() as? JsonObject
    val path = r?.s("url") ?: throw ApiException("Home Assistant gave no stream for $cameraId")
    return if ("://" in path) path else base + path
}

/** A still from the camera, as JPEG (Home Assistant's camera proxy). */
suspend fun HaBackend.snapshot(cameraId: String): ByteArray = bytes("/api/camera_proxy/$cameraId")

// ---------- Files (the integration's file cache: prints it saw and timelapses it downloaded) ----------

/**
 * A file in the integration's cache. [path] is "SERIAL/prints/cache/123-name.3mf" (or ".../timelapse/x.mp4");
 * [thumb] the picture next to it, if any. [modified] is ISO local time.
 */
data class CachedFile(val name: String, val path: String, val size: Long, val modified: String, val thumb: String?) {
    /** Download address inside Home Assistant. */
    val url get() = "/api/bambu_lab/file_cache/$path"
    val thumbUrl get() = thumb?.let { "/api/bambu_lab/file_cache/$it" }
    /** The name without the integration's "<size>-" prefix and extensions. */
    val title get() = name.removePrefix("$size-").removeSuffix(".3mf").removeSuffix(".gcode").removeSuffix(".mp4")
    /** Where it lives on the printer's storage, as print_project_file wants it ("cache/123-name.3mf"). */
    val printerPath get() = path.substringAfter("/prints/", path)
}

fun parseFiles(text: String, key: String): List<CachedFile> =
    json.parseToJsonElement(text).jsonObject.a(key).orEmpty().mapNotNull { e ->
        val o = e.jsonObject
        CachedFile(o.s("filename") ?: return@mapNotNull null, o.s("path") ?: return@mapNotNull null, o.s("size")?.toLongOrNull() ?: 0,
            o.s("modified").orEmpty(), o.s("thumbnail_path"))
    }

/** Prints the integration has cached for [serial], newest first (empty if its file cache is off). */
suspend fun HaBackend.printHistory(serial: String) = parseFiles(get("/api/bambu_lab/print_history?serial=$serial"), "files")

suspend fun HaBackend.timelapses(serial: String) = parseFiles(get("/api/bambu_lab/videos?serial=$serial"), "videos")

/** Plate number and filaments ("type", "color", "id") of a cached print, from the slice info saved next to it. */
data class SliceInfo(val plate: Int, val filaments: List<Map<String, String>>)

suspend fun HaBackend.sliceInfo(f: CachedFile): SliceInfo? = runCatching {
    val xml = get("/api/bambu_lab/file_cache/" + f.path.removeSuffix(".3mf") + ".slice_info.config")
    val plate = Regex("""key="index"\s+value="(\d+)"""").find(xml)?.groupValues?.get(1)?.toIntOrNull() ?: 1
    val fil = Regex("""<filament\s+([^>]*)/?>""").findAll(xml).map { m ->
        Regex("""(\w+)="([^"]*)"""").findAll(m.groupValues[1]).associate { it.groupValues[1] to it.groupValues[2] }
    }.toList()
    SliceInfo(plate, fil)
}.getOrNull()

/**
 * Makes sure a cached print is on the printer's storage (the integration copies it back if it's gone) and returns
 * its path there, as print_project_file wants it.
 */
suspend fun HaBackend.ensureOnPrinter(serial: String, f: CachedFile): String {
    val r = post("/api/bambu_lab/ensure_cache_file", buildJsonObject { put("serial", serial); put("cache_path", f.path); put("expected_size", f.size) }.toString())
    val st = runCatching { json.parseToJsonElement(r).jsonObject }.getOrNull()
    return if (st?.s("status") == "use_legacy_path") st.s("detail")!!.trimStart('/') else f.printerPath
}

/** Starts a print file that is on the printer. [amsMapping]: the AMS tray (0-based, AMS 1 = 0–3) for each filament. */
suspend fun HaBackend.startPrint(p: Printer, path: String, plate: Int, amsMapping: List<Int>?, timelapse: Boolean, bedLeveling: Boolean, flowCali: Boolean, bedType: String = "auto") {
    if (p.model == "H3C") throw ApiException(H3C_PRINT_BLOCK)
    bambu("print_project_file", p, buildJsonObject {
        put("filepath", path); put("plate", plate); put("timelapse", timelapse); put("bed_leveling", bedLeveling)
        put("flow_cali", flowCali); if (this@startPrint is DirectPrinter || (this@startPrint as? PreferPrimaryBackend)?.usingPrimary == true) put("bed_type", bedType); put("vibration_cali", false); put("layer_inspect", true)
        val useAms = amsMapping?.any(::isAmsTrayId) == true
        put("use_ams", useAms)
        if (useAms) put("ams_mapping", amsMapping!!.joinToString(","))
    })
}

fun isDualNozzleModel(model: String): Boolean =
    model.contains("2D", ignoreCase = true) || model.startsWith("H2C", ignoreCase = true) || model.startsWith("H2D", ignoreCase = true)

/** The bed type names used by the printer's project-file command. */
fun buildPlateCode(label: String) = when (label) {
    "Textured PEI Plate" -> "textured_plate"
    "Smooth PEI Plate / High Temp Plate", "Smooth PEI Plate", "High Temp Plate" -> "hot_plate"
    "Cool Plate SuperTack" -> "supertack_plate"
    "Engineering Plate" -> "eng_plate"
    "Cool Plate" -> "cool_plate"
    else -> "auto"
}

/** The Handy label for a Bambu Studio plate value found in a 3MF's plate metadata. */
fun buildPlateLabel(value: String?) = when (value?.lowercase()) {
    "textured pei plate", "textured_plate" -> "Textured PEI Plate"
    "high temp plate", "hot plate", "hot_plate" -> "Smooth PEI Plate / High Temp Plate"
    "supertack plate", "supertack_plate" -> "Cool Plate SuperTack"
    "engineering plate", "eng_plate", "engineering_plate" -> "Engineering Plate"
    "cool plate", "cool_plate" -> "Cool Plate"
    else -> null
}

/** Stable key for a model filament; presets must never be reused solely because two models have the same slot number. */
fun filamentKey(type: String, colour: String) = "${type.trim().uppercase()}|${hexColor(colour).toString(16)}"

val AmsInfo.isHt: Boolean
    get() = model.equals("AMS HT", ignoreCase = true) || model.contains("HT", ignoreCase = true) || model.contains("N3S", ignoreCase = true)

/** The hottest drying setpoint the unit takes: the AMS 2 Pro stops at 65 °C, the AMS HT goes to 85 °C. */
val AmsInfo.maxDryingTemp: Int
    get() = if (isHt) 85 else 65

/** The absolute tray ID used by the printer protocol: standard AMS 0–103, AMS HT 128–135. */
fun AmsInfo.isSingleSlot() = isHt || protocolId?.let { it >= 128 } == true
fun AmsInfo.slotCount() = when { model == "AMS 3H" -> 9; isSingleSlot() -> 1; else -> 4 }
fun AmsInfo.isAms2Pro() = model != "AMS 3H" && !isSingleSlot() && !model.contains("Lite", ignoreCase = true) && (
    model.contains("2 Pro", ignoreCase = true) || model.contains("N3F", ignoreCase = true) || model.contains("AMS 2", ignoreCase = true) ||
    ids.containsKey("binary_sensor.drying") || ids.containsKey("sensor.remaining_drying_time") || ids.containsKey("sensor.drying_target_temp") ||
    ids.keys.any { it.contains("drying") }
)
fun AmsInfo.supportsDrying() = isAms2Pro() || isHt || isSingleSlot()
fun AmsInfo.displayName() = if (model == "AMS 3H") model else if (isSingleSlot()) "AMS HT" else "AMS ${'A' + index - 1}"
fun AmsInfo.modelBadge(): String? = when {
    isAms2Pro() -> "AMS 2 Pro"
    model.contains("Lite", ignoreCase = true) -> "AMS Lite"
    else -> null
}

/** The protocol's AMS unit ID; unlike [index], HT units start at 128. */
fun AmsInfo.amsId(): Int = protocolId?.takeIf { !isSingleSlot() || it >= 128 } ?: if (isSingleSlot()) 128 else index - 1

fun AmsInfo.trayId(slot: Int): Int {
    require(slot in 0 until slotCount())
    // Encoded source, not the four-slot project-file mapping (32 * 4 would collide with AMS HT).
    if (model == "AMS 3H") return (32 shl 8) + slot
    return if (isSingleSlot()) amsId() else amsId() * 4 + slot
}

/** Returns this AMS's physical slot for an absolute tray ID, or null when it belongs elsewhere. */
fun AmsInfo.slotForTrayId(id: Int): Int? {
    if (model == "AMS 3H") return (id - (32 shl 8)).takeIf { it in 0..8 }
    return if (isSingleSlot()) id.takeIf { it == amsId() }?.let { 0 }
    else id.takeIf { it in amsId() * 4 until (amsId() + 1) * 4 }?.minus(amsId() * 4)
}

fun isAmsTrayId(id: Int) = id in 0..103 || id in 128..135

fun AmsInfo.slotLabel(slot: Int) = if (model == "AMS 3H") "Tool ${slot + 1}" else "${'A' + index - 1}${slot + 1}"

/** The spool currently feeding the toolhead (from AMS or external holder). */
fun Printer.activeSpool(): Pair<String, Spool>? {
    ams.forEach { (a, spools) ->
        spools.forEachIndexed { i, s ->
            if (s != null && s.active) return a.slotLabel(i) to s
        }
    }
    external.forEach { s ->
        if (s.active) return externalBadge(s.slot) to s
    }
    return null
}

/** The active plate index parsed from [Printer.gcodeFile] or [Printer.task], or null when unknown. */
fun Printer.activePlate(): Int? =
    listOfNotNull(gcodeFile, task).firstNotNullOfOrNull { s ->
        Regex("""plate[_\s](\d+)""", RegexOption.IGNORE_CASE).find(s)?.groupValues?.get(1)?.toIntOrNull()
    }

/** What one AMS slot on the printer picture shows. */
sealed interface AmsSlotArt {
    /** A spool whose filament is known, in its colour (ARGB). */
    data class Loaded(val color: Long) : AmsSlotArt
    /** The AMS reports nothing in the slot. */
    data object Empty : AmsSlotArt
    /** A spool of unknown filament, or no tray state from the printer yet: never drawn as a white spool. */
    data object Unknown : AmsSlotArt
}

/** The slots of the printer's first AMS, in order, for the printer picture (empty when it has none). */
fun Printer.amsSlotArt(): List<AmsSlotArt> = ams.firstOrNull()?.second.orEmpty().map { s ->
    when {
        s == null -> AmsSlotArt.Unknown
        s.empty -> AmsSlotArt.Empty
        // "?" is the integration's "spool present but not set up": its colour isn't the filament's.
        s.known && s.type != "?" -> AmsSlotArt.Loaded(s.color)
        else -> AmsSlotArt.Unknown
    }
}

/** The currently loaded absolute tray IDs (plus 254 and 255 for external spools). */
fun Printer.loadedTrayIds(): Set<Int> = ams.flatMap { (a, spools) ->
    spools.mapIndexedNotNull { i, s -> s?.takeIf { it.known }?.let { a.trayId(i) } }
}.toSet() + external.mapNotNull { s -> if (s.known) s.externalTray else null }

/** H3C reports a physical input id. Older printers use 254 and 255 for the two holders. */
val Spool.externalTray: Int get() = externalId ?: if (slot == 0) 254 else 255

/** The external spool on this tray, if its state has arrived. */
fun Printer.externalSpool(tray: Int): Spool? = external.firstOrNull { it.externalTray == tray }

/** The tray a filament prints from when nothing matches it: on a printer with no AMS and one external spool reporting, that
 *  spool's holder, whose filament is often simply not set (254 when the only holder, or no holder at all, has not reported);
 *  otherwise none (-1), so two holders are never guessed between. */
fun Printer.unmatchedFallbackTray(): Int = when {
    ams.isNotEmpty() -> -1
    external.isEmpty() -> if (info.external.size <= 1) 254 else -1
    external.size == 1 -> external.single().externalTray
    else -> -1
}

/** [index] is the holder ([Spool.slot]), not a position in [Printer.external], which skips holders that do not report. */
fun Printer.externalBadge(index: Int): String = if (model == "H3C") "Ext ${index + 1}" else if (info.external.size > 1) "Ext ${index + 1}" else "Ext"
fun Printer.externalTitle(index: Int): String =
    if (model == "H3C") "Tool ${index + 1} external input" else if (info.external.size > 1) "External Spool ${index + 1} (${if (index == 0) "Left / Main" else "Right / Aux"})" else "External Spool"

/**
 * Whether an AMS is known to feed the nozzle on [side] ("left" or "right"). Only an explicit left/right (or a track
 * switch, which reaches both) counts: "main"/"aux" are not tied to a side, and with no reading nothing is assumed, so a
 * wrong guess can never hide a spool slot. (The LAN decode of the `info` nibble is still unconfirmed on hardware.)
 */
fun Printer.nozzleHasAms(side: String): Boolean {
    if (!isDualNozzle) return ams.isNotEmpty()
    return ams.any { (a, _) ->
        when (amsConnectedNozzle(a)?.lowercase()) {
            "track_switch" -> true
            "left" -> side.equals("left", ignoreCase = true)
            "right" -> side.equals("right", ignoreCase = true)
            else -> false
        }
    }
}

fun Printer.externalSpoolHasAms(index: Int): Boolean {
    val side = if (isDualNozzle) (if (index == 0) "left" else "right") else "left" // single nozzle: any AMS feeds it
    return nozzleHasAms(side)
}

/**
 * Matches Bambu Handy visual behaviour: an external spool slot is hidden when an AMS feeds that inlet/nozzle,
 * unless the external spool is actively in use (active feeding) or has a configured/known filament.
 */
fun Printer.shouldShowExternalSpool(index: Int): Boolean { // index: the holder, [Spool.slot]
    val s = external.firstOrNull { it.slot == index } ?: return false
    if (s.active || s.known) return true
    if (externalSpoolHasAms(index)) return false
    return true
}

/** The external spools that should be visually rendered according to Handy's display rules, each with its holder index. */
fun Printer.visibleExternalSpools(): List<Pair<Int, Spool>> =
    external.mapNotNull { s -> if (shouldShowExternalSpool(s.slot)) s.slot to s else null }

/** The loaded spools with their absolute tray IDs (254 and 255 for external spools), in AMS order. */
fun Printer.loadedSpools(): List<Pair<Int, Spool>> =
    ams.flatMap { (a, spools) -> spools.mapIndexedNotNull { i, s -> s?.takeIf { it.known }?.let { a.trayId(i) to it } } } +
        external.mapNotNull { s -> if (s.known) s.externalTray to s else null }

/** A colour as "#RRGGBB". */
fun colorHex(c: Long) = "#" + (c and 0xFFFFFF).toString(16).padStart(6, '0').uppercase()

/** For each filament of a print, the loaded tray that matches best: same type and nearest colour; null if none fits. */
fun autoMapping(p: Printer, filaments: List<Map<String, String>>): List<Int>? {
    val trays = p.ams.flatMap { (a, spools) -> spools.mapIndexedNotNull { i, s -> s?.takeIf { it.known }?.let { a.trayId(i) to it } } } +
        p.external.mapNotNull { s -> if (s.known) s.externalTray to s else null }
    if (trays.isEmpty() || filaments.isEmpty()) return null
    val mapped = filaments.map { f ->
        val want = hexColor(f["color"])
        val sameType = trays.filter { it.second.type.equals(f["type"], ignoreCase = true) }
        sameType.minByOrNull { colorDistance(it.second.color, want) }?.first ?: -1
    }
    return mapped.takeIf { it.all { slot -> slot >= 0 } }
}

fun colorDistance(a: Long, b: Long): Int {
    fun ch(c: Long, s: Int) = ((c shr s) and 0xFF).toInt()
    return listOf(16, 8, 0).sumOf { s -> (ch(a, s) - ch(b, s)).let { it * it } }
}
