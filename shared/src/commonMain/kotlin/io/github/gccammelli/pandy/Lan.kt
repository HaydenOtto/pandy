package io.github.gccammelli.pandy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.math.roundToInt
import kotlin.time.Clock

/*
 * Direct mode: Pandy talks to the printer itself on the local network, the way Bambu Studio does in LAN mode.
 *  - MQTT over TLS on port 8883 (user "bblp", password the printer's access code): the printer reports its state on
 *    device/<serial>/report and takes commands on device/<serial>/request.
 *  - Camera: RTSP over TLS on port 322 (X1, H2, H3C) or a JPEG stream over TLS on port 6000 (P1, A1).
 * The printer's certificate is checked against Bambu's device CAs (bundled) and must name the printer's serial.
 *
 * [DirectPrinter] presents all this as a small pretend Home Assistant (same entities as the Bambu Lab integration),
 * so every screen works the same in both modes.
 */

/** A printer on the local network: [model] is Bambu's short name ("X1C", "P1S", "A1"). */
/** [name] is what the printer calls itself (set on its screen; it announces it), shown like Handy shows it. */
data class LanConfig(val ip: String, val serial: String, val code: String, val model: String, val name: String = "")

/** One MQTT session with the printer. [run] connects, subscribes, hands each report to [onMessage] and returns or throws when the connection drops. */
interface LanLink {
    suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit)
    fun publish(payload: String)
    fun close()
}

expect fun lanLink(c: LanConfig): LanLink

/** Streams the P1/A1 camera's JPEG frames until cancelled or the connection drops. */
expect suspend fun lanJpegStream(c: LanConfig, onFrame: (ByteArray) -> Unit)

/** A printer that announced itself on the network (Bambu printers broadcast SSDP on port 2021). */
data class FoundPrinter(val ip: String, val serial: String, val model: String, val name: String)

/** Listens for printers' announcements for [millis]. */
expect suspend fun discoverPrinters(millis: Long): List<FoundPrinter>

/** Bambu's model codes (SSDP and serial prefixes) → the names Handy shows. */
fun modelName(code: String?, serial: String = ""): String = when {
    // The serial also identifies manually added printers and firmware with an unfamiliar SSDP name.
    serial.startsWith("32X", ignoreCase = true) || code.equals("N10", true) ||
        code.equals("H3C", true) || code.equals("Bambu Lab H3C", true) -> "H3C"
    code == null || code.isBlank() -> when {
        serial.startsWith("H2DPRO", ignoreCase = true) || serial.startsWith("H2D Pro", ignoreCase = true) || serial.startsWith("MOCK-H2DPRO", ignoreCase = true) -> "H2D Pro"
        serial.startsWith("MOCK-H2C", ignoreCase = true) -> "H2C"
        serial.startsWith("MOCK-A2L", ignoreCase = true) -> "A2L"
        else -> when (serial.take(3).uppercase()) {
            "00M" -> "X1C"; "00W" -> "X1"; "03W" -> "X1E"; "01S" -> "P1P"; "01P" -> "P1S"; "22E" -> "P2S"
            "039" -> "A1"; "030" -> "A1 mini"; "094" -> "H2D"; "239" -> "H2S"; "20P" -> "X2D"
            "31B" -> "H2C"; "H2C" -> "H2C"; "A2L" -> "A2L"
            else -> "Bambu printer"
        }
    }
    code.contains("X1-Carbon", true) || code == "BL-P001" -> "X1C"
    code.contains("X1E", true) || code == "C13" -> "X1E"
    code == "BL-P002" -> "X1"
    code == "C11" -> "P1P"
    code == "C12" -> "P1S"
    code == "N7" -> "P2S"
    code == "N2S" -> "A1"
    code == "N1" -> "A1 mini"
    code == "O1D" -> "H2D"
    code == "O1S" -> "H2S"
    code.equals("N6", true) || code.equals("X2D", true) -> "X2D"
    code.equals("H2C", true) || code.equals("Bambu Lab H2C", true) -> "H2C"
    code.equals("H2DPRO", true) || code.equals("H2D Pro", true) || code.equals("Bambu Lab H2D Pro", true) || code.equals("Bambu Lab H2DPRO", true) -> "H2D Pro"
    code.equals("A2L", true) || code.equals("Bambu Lab A2L", true) -> "A2L"
    else -> code
}

/** X1, X2, H2, H3C and P2 cameras stream RTSP; P1 and A1 send JPEG frames. */
fun rtspCamera(model: String) = model == "H3C" || model.startsWith("X1") || model.startsWith("H2") || model.startsWith("P2") || model.startsWith("X2")

/** Merges a report into the last one: printers (P1, A1) send only what changed. Objects merge; arrays and values replace. */
fun deepMerge(old: JsonObject, new: JsonObject): JsonObject = JsonObject(old + new.mapValues { (k, v) ->
    val o = old[k]
    if (o is JsonObject && v is JsonObject) deepMerge(o, v) else v
})

/**
 * Merges a printer message into the last report. A full status (`push_status` with `msg` 0 or absent, as the X1
 * always sends) lists every AMS unit, so its list replaces the old one: unplugged units and fields the firmware
 * stopped sending go. Anything else is a delta that names only what changed: its units and their trays merge by id.
 */
fun mergeReport(old: JsonObject, msg: JsonObject, h3c: Boolean = false): JsonObject {
    val merged = deepMerge(old, msg)
    val print = msg.o("print") ?: return merged
    if (print.str("command") == "push_status" && (print.int("msg") ?: 0) == 0) return merged
    // Tool ids change when picked up. Keep deltas keyed by the physical address.
    val previous = old.o("print") ?: return merged
    var current = merged.getValue("print").jsonObject
    val nozzles = print.o("device")?.o("nozzle")?.a("info")
    val last = previous.o("device")?.o("nozzle")?.a("info")
    if (h3c && nozzles != null && last != null) {
        val tools = last.filterIsInstance<JsonObject>()
        val updates = nozzles.filterIsInstance<JsonObject>().mapNotNull { delta ->
            if ("addr_id" in delta) return@mapNotNull delta
            val id = delta.int("id") ?: return@mapNotNull null
            val address = tools.singleOrNull { it.int("id") == id }?.get("addr_id") ?: return@mapNotNull null
            JsonObject(delta + ("addr_id" to address))
        }
        // A pickup may arrive before the return. Don't keep two mounted tools or a stale heat target.
        val pickup = updates.singleOrNull { it.int("id") == 0 }?.int("addr_id")
        val prior = JsonArray(tools.map {
            if (pickup != null && it.int("id") == 0 && it.int("addr_id") != pickup)
                JsonObject(it - "id" - "temp") else it
        })
        val info = mergeById(prior, JsonArray(updates), "addr_id") { prev, delta ->
            val changed = "id" in delta && delta.int("id") != prev.int("id")
            deepMerge(if (changed) JsonObject(prev - "temp") else prev, delta)
        }
        current = deepMerge(current, buildJsonObject { putJsonObject("device") { putJsonObject("nozzle") { put("info", info) } } })
    }
    val virtual = print.a("vir_slot")
    val oldVirtual = previous.a("vir_slot")
    if (h3c && virtual != null && oldVirtual != null) {
        current = JsonObject(current + ("vir_slot" to mergeById(oldVirtual, virtual) { prev, slot ->
            if (slot.keys.all { it == "id" || it == "state" }) slot else deepMerge(prev, slot)
        }))
    }
    fun result() = JsonObject(merged + ("print" to current))
    val units = print.o("ams")?.a("ams") ?: return result()
    val oldUnits = previous.o("ams")?.a("ams") ?: return result()
    val list = mergeById(oldUnits, units) { prev, unit ->
        var u = deepMerge(prev, unit)
        val zones = unit.a("zone_info")
        val prior = prev.a("zone_info")
        if (h3c && zones != null && prior != null)
            u = JsonObject(u + ("zone_info" to mergeById(prior, zones, "zone_id", ::deepMerge)))
        val prevTrays = prev["tray"] as? JsonArray ?: return@mergeById u
        val trays = unit["tray"] as? JsonArray ?: return@mergeById u
        // A tray named by its id alone (or id and state) was emptied: its old filament must not survive.
        JsonObject(u + ("tray" to mergeById(prevTrays, trays) { pt, t -> if (t.keys.all { it == "id" || it == "state" }) t else deepMerge(pt, t) }))
    }
    // The message had print.ams.ams, so the merged report has them too.
    val mergedPrint = current
    return JsonObject(merged + ("print" to JsonObject(mergedPrint + ("ams" to JsonObject(mergedPrint.getValue("ams").jsonObject + ("ams" to list))))))
}

/** [old] with each entry of [new] merged into the one with its id, or added after them. Entries without an id are left out. */
private fun mergeById(old: JsonArray, new: JsonArray, key: String = "id", merge: (JsonObject, JsonObject) -> JsonObject): JsonArray {
    val byId = LinkedHashMap<Int, JsonObject>()
    for (o in old.filterIsInstance<JsonObject>()) byId[o.int(key) ?: continue] = o
    for (n in new.filterIsInstance<JsonObject>()) {
        val id = n.int(key) ?: continue
        val prev = byId[id]
        byId[id] = if (prev != null) merge(prev, n) else n
    }
    return JsonArray(byId.values.toList())
}

private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.int(k: String) = str(k)?.toDoubleOrNull()?.toInt()
private fun JsonObject.dbl(k: String) = str(k)?.toDoubleOrNull()
private fun JsonElement?.flagValue(): Boolean? = (this as? JsonPrimitive)?.contentOrNull?.let {
    when (it.lowercase()) {
        "on", "true", "1", "enable", "enabled" -> true
        "off", "false", "0", "disable", "disabled" -> false
        else -> null
    }
}
private fun JsonObject.flag(k: String): Boolean? = this[k].flagValue() ?: (this[k] as? JsonObject)?.get("enable").flagValue()
private fun JsonObject.bit(k: String, bit: Int): Boolean? = str(k)?.toLongOrNull()?.let { (it and (1L shl bit)) != 0L }
private fun JsonObject.hexBit(k: String, bit: Int): Boolean? = str(k)?.let { hexFlag(it, bit) }

/**
 * Bit [bit] of a hex capability field such as "fun" (BambuStudio's `get_flag_bits`). Parsed unsigned, so a 64-bit
 * value with its top bit set still reads; null when the text isn't hex.
 */
internal fun hexFlag(hex: String, bit: Int): Boolean? =
    hex.trim().removePrefix("0x").removePrefix("0X").toULongOrNull(16)?.let { (it shr bit) and 1uL == 1uL }

/** [count] bits of a hex capability field from [start], parsed unsigned like [hexFlag]; null when the text isn't hex. */
internal fun hexBits(hex: String, start: Int, count: Int): Int? =
    hex.trim().removePrefix("0x").removePrefix("0X").toULongOrNull(16)?.let { ((it shr start) and ((1uL shl count) - 1uL)).toInt() }

/** "fun" bit 29: Developer Mode is off, so the printer only takes commands signed by Bambu's own apps. */
internal const val FUN_SIGNED_COMMANDS = 29

/** "fun" bit 39: the firmware takes the bed target as a `set_bed_temp` command (BambuStudio's `m_support_mqtt_bet_ctrl`). */
internal const val FUN_MQTT_BED_TEMP = 39
private fun JsonObject.layerInt(k: String, live: Boolean, progress: Int): Int? {
    val top = int(k)
    val nested = o("3D")?.int(k)
    // Some firmware leaves the legacy top-level field at zero while updating the 3D block.
    return when {
        top != null && !(live && progress > 0 && top == 0 && nested != null && nested > 0) -> top
        live && progress > 0 -> nested
        else -> null // Do not expose a stale nested value after a print has finished.
    }
}

/** Fan speed 0–15 → percent in tens, as the Home Assistant integration rounds it. */
fun fanPercent(raw: String?): Int = raw?.toIntOrNull()?.let { (it / 15.0 * 100 / 10).roundToInt() * 10 } ?: 0

/** The printer's gcode_state → the integration's print_status. */
fun printStatus(gcodeState: String?): String = when (gcodeState?.uppercase()) {
    null, "" -> "idle"
    "RUNNING" -> "running"; "PAUSE" -> "pause"; "FINISH" -> "finish"; "FAILED" -> "failed"; "PREPARE" -> "prepare"; "SLICING" -> "slicing"
    else -> gcodeState.lowercase()
}

/** The printer's stage numbers (stg_cur) → the integration's stage keys (the common ones). */
fun stageName(n: Int?): String = when (n) {
    null, -1, 255 -> "idle"
    0 -> "printing"; 1 -> "auto_bed_leveling"; 2 -> "heatbed_preheating"; 3 -> "sweeping_xy_mech_mode"; 4 -> "changing_filament"
    5 -> "m400_pause"; 6 -> "paused_filament_runout"; 7 -> "heating_hotend"; 8 -> "calibrating_extrusion"; 9 -> "scanning_bed_surface"
    10 -> "inspecting_first_layer"; 11 -> "identifying_build_plate_type"; 12, 18 -> "calibrating_micro_lidar"; 13 -> "homing_toolhead"
    14 -> "cleaning_nozzle_tip"; 15 -> "checking_extruder_temperature"; 16 -> "paused_user"; 17 -> "paused_front_cover_falling"
    19 -> "calibrating_extrusion_flow"; 20 -> "paused_nozzle_temperature_malfunction"; 21 -> "paused_heat_bed_temperature_malfunction"
    22 -> "filament_unloading"; 23 -> "paused_skipped_step"; 24 -> "filament_loading"; 25 -> "calibrating_motor_noise"
    26 -> "paused_ams_lost"; 29 -> "cooling_chamber"; 30 -> "paused_user_gcode"; 34 -> "paused_first_layer_error"; 35 -> "paused_nozzle_clog"
    39 -> "calibrate_nozzle_offset"
    49 -> "heating_chamber"; 54 -> "waiting_for_heatbed_temperature"
    else -> "stage_$n"
}

/**
 * Newer firmware sends nozzle codes ("HS01", "HH01"): the 2nd letter is the flow (S, A, X standard; H, E high flow;
 * U TPU high flow; B E3D high flow, as Bambu Studio's DevNozzleSystem reads them), the last two digits the material.
 * Named as the Bambu Lab integration names them, except E3D ("e3d_high_flow_…", which it names like a standard
 * nozzle). A flow letter Pandy doesn't know keeps the code, so it is never taken for a standard nozzle.
 */
fun nozzleTypeName(t: String): String {
    if (t.length != 4 || !t[0].isLetter() || !t.drop(2).all { it.isDigit() }) return t
    val material = when (t.substring(2)) { "00" -> "stainless_steel"; "01" -> "hardened_steel"; "05" -> "tungsten_carbide"; else -> "unknown" }
    return when (t[1]) {
        'S', 'A', 'X' -> material
        'H', 'E' -> "high_flow_$material"
        'U' -> "tpu_high_flow"
        'B' -> "e3d_high_flow_$material"
        else -> t
    }
}

/** An HMS entry's attr and code → "HMS_0300_0100_0001_0007". */
fun hmsCode(attr: Long, code: Long): String {
    fun h(v: Long) = v.toString(16).uppercase().padStart(4, '0')
    return "HMS_${h(attr shr 16)}_${h(attr and 0xFFFF)}_${h(code shr 16)}_${h(code and 0xFFFF)}"
}

/**
 * The entities the Bambu Lab integration would show for this report, keyed like its registry ("domain", translation
 * key, unique-id suffix, device) so [printersFrom] reads them unchanged. [online]: a report arrived recently.
 */
fun lanEntities(c: LanConfig, r: JsonObject, online: Boolean, job: LanJob? = null): List<Pair<LanRow, Entity>> {
    val p = r.o("print") ?: JsonObject(emptyMap())
    val out = mutableListOf<Pair<LanRow, Entity>>()
    fun add(domain: String, key: String, state: Any?, attrs: JsonObject = JsonObject(emptyMap()), device: String = "printer", uid: String = key, deviceModel: String = "", trayAmsId: Int? = null) {
        val id = "$domain.pandy_${c.serial.lowercase()}_${uid.lowercase()}"
        out += LanRow(device, domain, key, uid, id, deviceModel, trayAmsId) to Entity(id, state?.toString() ?: "unknown", attrs)
    }
    val connected = if (online) "on" else "off"
    add("binary_sensor", "online", connected)
    // Developer Mode off = the printer only takes commands signed by Bambu's own apps (bit 0x20000000 of "fun", as
    // the Home Assistant integration reads it): status still flows, controls don't.
    val signed = p.hexBit("fun", FUN_SIGNED_COMMANDS) ?: false
    add("binary_sensor", "developer_lan_mode", if (signed) "off" else "on")
    p.o("ipcam")?.let { add("binary_sensor", "timelapse", if (it.str("timelapse") == "enable") "on" else "off") }
    val hms = (p["hms"] as? JsonArray).orEmpty().mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        hmsCode(o.str("attr")?.toLongOrNull() ?: return@mapNotNull null, o.str("code")?.toLongOrNull() ?: 0)
    }
    add("binary_sensor", "hms_errors", if (hms.isEmpty()) "off" else "on", buildJsonObject {
        put("Count", hms.size)
        hms.forEachIndexed { i, code ->
            put("${i + 1}-Code", code); put("${i + 1}-Error", "Printer message ${code.removePrefix("HMS_").replace('_', '-')}")
            put("${i + 1}-Wiki", "https://wiki.bambulab.com/en/x1/troubleshooting/hmscode/${code.removePrefix("HMS_")}")
        }
    }, uid = "hms")
    val err = p.int("print_error") ?: 0
    add("binary_sensor", "print_error", if (err != 0) "on" else "off", if (err != 0) buildJsonObject {
        val hex = err.toLong().toString(16).uppercase().padStart(8, '0')
        put("code", "${hex.take(4)}_${hex.drop(4)}"); put("error", "Print error ${hex.take(4)}-${hex.drop(4)}")
    } else JsonObject(emptyMap()))
    listOf("pause", "resume", "stop").forEach { add("button", it, "unknown") }
    add("camera", "camera", if (online) "streaming" else "unavailable")
    add("switch", "camera", "on")
    // These are reported only by firmware that supports the corresponding XCam/print option.
    val xcam = p.o("xcam") ?: r.o("xcam")
    val pm = xcam?.flag("printing_monitor") ?: xcam?.flag("spaghetti_detector") ?: p.hexBit("cfg", 15)
    pm?.let { enabled ->
        val printHalt = xcam?.flag("printing_monitor_print_halt") ?: xcam?.o("printing_monitor")?.flag("print_halt") ?: xcam?.flag("print_halt") ?: (p.str("cfg")?.let { hexBits(it, 13, 2) }?.let { it != 0 })
        add("switch", "printing_monitor", if (enabled) "on" else "off", buildJsonObject {
            printHalt?.let { put("print_halt", it) }
        })
    }
    val bpm = xcam?.flag("buildplate_marker_detector")
    bpm?.let { enabled ->
        val printHalt = xcam?.flag("buildplate_marker_detector_print_halt") ?: xcam?.o("buildplate_marker_detector")?.flag("print_halt") ?: xcam?.flag("print_halt")
        add("switch", "buildplate_marker_detector", if (enabled) "on" else "off", buildJsonObject {
            printHalt?.let { put("print_halt", it) }
        })
    }
    val fli = xcam?.flag("first_layer_inspector") ?: p.hexBit("cfg", 12)
    fli?.let { enabled ->
        val printHalt = xcam?.flag("first_layer_inspector_print_halt") ?: xcam?.o("first_layer_inspector")?.flag("print_halt") ?: xcam?.flag("print_halt")
        add("switch", "first_layer_inspector", if (enabled) "on" else "off", buildJsonObject {
            printHalt?.let { put("print_halt", it) }
        })
    }
    (xcam?.flag("plate_offset_switch") ?: xcam?.flag("buildplate_align_detector") ?: xcam?.bit("cfg", 20))?.let {
        add("switch", "plate_offset_switch", if (it) "on" else "off")
    }
    (xcam?.flag("fod_check") ?: xcam?.bit("cfg", 21))?.let {
        add("switch", "fod_check", if (it) "on" else "off")
    }
    (xcam?.flag("model_movement_check") ?: xcam?.flag("displacement_detector") ?: xcam?.bit("cfg", 22))?.let {
        add("switch", "model_movement_check", if (it) "on" else "off")
    }
    listOf("spaghetti_detector", "pileup_detector", "air_print_detector", "clump_detector")
        .forEach { module ->
            xcam?.flag(module)?.let { enabled ->
                val printHalt = xcam.flag("${module}_print_halt") ?: xcam.o(module)?.flag("print_halt") ?: xcam.flag("print_halt")
                add("switch", module, if (enabled) "on" else "off", buildJsonObject {
                    printHalt?.let { put("print_halt", it) }
                })
            }
        }
    val printOptions = p.o("print_option") ?: r.o("print_option")
    // Legacy firmware puts these values in home_flag; newer firmware mirrors them in the hex cfg bitmap.
    (printOptions?.flag("auto_recovery") ?: p.flag("auto_recovery") ?: p.bit("home_flag", 4) ?: p.hexBit("cfg", 16))?.let { add("switch", "auto_recovery", if (it) "on" else "off") }
    (printOptions?.flag("auto_switch_filament") ?: p.flag("auto_switch_filament") ?: p.bit("home_flag", 10) ?: p.hexBit("cfg", 18))?.let { add("switch", "auto_switch_filament", if (it) "on" else "off") }
    val supportTangle = (printOptions?.get("filament_tangle_detect") != null) || (p.bit("home_flag", 19) == true) || (p.hexBit("fun", 9) == true)
    if (supportTangle) {
        val tangle = printOptions?.flag("filament_tangle_detect") ?: p.flag("filament_tangle_detect") ?: p.hexBit("cfg", 23) ?: p.bit("home_flag", 20)
        tangle?.let { add("switch", "filament_tangle_detect", if (it) "on" else "off") }
    }
    (printOptions?.flag("sound_enable") ?: printOptions?.flag("prompt_sound") ?: p.flag("prompt_sound") ?: p.hexBit("cfg", 22) ?: p.bit("home_flag", 17))?.let { add("switch", "prompt_sound", if (it) "on" else "off") }
    val supportBlob = (printOptions?.get("nozzle_blob_detect") != null) || (p.bit("home_flag", 25) == true) || (p.hexBit("fun2", 15) == true) || (p.hexBit("fun", 13) == true)
    if (supportBlob) {
        val blob = printOptions?.flag("nozzle_blob_detect") ?: p.bit("home_flag", 24) ?: (p.hexBit("cfg", 43)?.let { it || (p.hexBit("cfg", 44) == true) })
        blob?.let { add("switch", "nozzle_blob_detect", if (it) "on" else "off") }
    }
    p.hexBit("cfg", 19)?.let { add("switch", "print_cache", if (it) "on" else "off") }
    if (c.model !in listOf("A1", "A1 mini", "P1P", "A2L")) {
        (p.flag("door_open_check") ?: (p.str("cfg")?.let { hexBits(it, 20, 2) }?.let { it != 0 }) ?: p.bit("home_flag", 26))?.let { add("switch", "door_open_check", if (it) "on" else "off") }
        // Only home_flag bit 23 follows the door: on a real X1C `stat` bit 23 stays set whether the door is open or closed.
        p.bit("home_flag", 23)?.let { add("binary_sensor", "door_open", if (it) "on" else "off") }
    }
    val light = (p["lights_report"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.firstOrNull { it.str("node") == "chamber_light" }?.str("mode")
    add("light", "chamber_light", if (light == "on") "on" else "off")
    for ((key, raw) in listOf("cooling_fan" to "cooling_fan_speed", "aux_fan" to "big_fan1_speed", "chamber_fan" to "big_fan2_speed")) {
        val pct = fanPercent(p.str(raw))
        add("fan", key, if (pct > 0) "on" else "off", buildJsonObject { put("percentage", pct) })
        add("sensor", "${key}_speed", pct)
    }
    add("sensor", "heatbreak_fan_speed", fanPercent(p.str("heatbreak_fan_speed")))
    add("number", "target_bed_temperature", p.dbl("bed_target_temper")?.toInt() ?: 0, buildJsonObject { put("min", 0); put("max", 120) })
    val speed = when (p.int("spd_lvl")) { 1 -> "silent"; 3 -> "sport"; 4 -> "ludicrous"; else -> "standard" }
    add("select", "printing_speed", speed, buildJsonObject { putJsonArray("options") { listOf("silent", "standard", "sport", "ludicrous").forEach { add(JsonPrimitive(it)) } } })
    add("sensor", "speed_profile", speed)
    val deviceObj = p.o("device") ?: r.o("device")
    val extruder = deviceObj?.o("extruder")
    val extruderInfo = (extruder?.get("info") as? JsonArray)?.mapNotNull { it as? JsonObject }
    // Single-nozzle printers (X1C, P1S…) also report one extruder entry, with id 0; only two entries mean a dual-nozzle printer.
    if (extruderInfo != null && extruderInfo.size > 1) {
        extruderInfo.forEach { entry ->
            val id = entry.int("id")
            val rawTemp = entry.str("temp")?.toLongOrNull() ?: entry.int("temp")?.toLong()
            val temp = rawTemp?.let { (it and 0xFFFFL).toDouble() }
            val target = rawTemp?.let { ((it ushr 16) and 0xFFFFL).toInt() }
            val prefix = if (id == 1) "left" else if (id == 0) "right" else null
            if (prefix != null) {
                temp?.let { add("sensor", "${prefix}_nozzle_temp", it) }
                target?.let { add("sensor", "${prefix}_target_nozzle_temp", it) }
                target?.let { add("number", "target_${prefix}_nozzle_temperature", it, buildJsonObject { put("min", 0); put("max", 320) }) }
            }
        }
        val extState = extruder.int("state") ?: 0
        val activeIdx = (extState ushr 4) and 0xF
        add("sensor", "active_nozzle", if (activeIdx == 1) "left" else "right")
    }
    val nozzleInfo = (deviceObj?.o("nozzle")?.get("info") as? JsonArray)?.mapNotNull { it as? JsonObject }
    val h3c = c.model == "H3C"
    val tools = if (h3c) nozzleInfo.orEmpty().filter { it.int("addr_id") in 0..8 } else emptyList()
    val mounted = tools.singleOrNull { it.int("id") == 0 }
    if (h3c) {
        val rack = buildJsonObject {
            put("tools", JsonArray(tools.map { tool ->
                JsonObject(tool.filterKeys { it in setOf("addr_id", "id", "type", "diameter", "temp", "snow") })
            }))
        }
        add("sensor", "print_tools", mounted?.int("addr_id")?.plus(1), rack)
    } else if (nozzleInfo != null && nozzleInfo.size > 1) {
        nozzleInfo.forEach { entry ->
            val id = entry.int("id")
            val prefix = if (id == 1) "left" else if (id == 0) "right" else null
            if (prefix != null) {
                (entry.str("diameter") ?: entry.dbl("diameter")?.toString())?.let { add("sensor", "${prefix}_nozzle_diameter", it) }
                entry.str("type")?.let { add("sensor", "${prefix}_nozzle_type", nozzleTypeName(it)) }
            }
        }
    }
    // The H3C legacy fields can show a parked tool while another is printing.
    val packed = mounted?.int("temp")
    val actual = if (h3c) packed?.and(65535)?.takeIf { it in 0..500 }?.toDouble() else p.dbl("nozzle_temper")
    val target = if (h3c) packed?.ushr(16)?.takeIf { it in 0..500 } else p.dbl("nozzle_target_temper")?.toInt()
    add("sensor", "nozzle_temp", actual)
    add("sensor", "target_nozzle_temp", target)
    add("number", "target_nozzle_temperature", if (h3c) target else target ?: 0, buildJsonObject { put("min", 0); put("max", 320) })
    add("sensor", "bed_temp", p.dbl("bed_temper"))
    add("sensor", "target_bed_temp", p.dbl("bed_target_temper")?.toInt())
    (p.str("bed_type") ?: p.str("print_bed_type"))?.let { add("sensor", "print_bed_type", it) }
    // Only enclosed printers with a chamber sensor report it (X1, H2, H3C); P1S shows none, like Handy. Newer firmware moved it under device.ctc.
    (p.dbl("chamber_temper") ?: p.o("device")?.o("ctc")?.o("info")?.dbl("temp"))?.takeIf { c.model == "H3C" || c.model.startsWith("X1") || c.model.startsWith("H2") || c.model.startsWith("P2") || c.model.startsWith("X2") }?.let { add("sensor", "chamber_temp", it) }
    val status = if (!online) "offline" else printStatus(p.str("gcode_state"))
    add("sensor", "print_status", status)
    add("sensor", "stage", stageName(p.int("stg_cur")))
    add("sensor", "print_progress", p.int("mc_percent") ?: 0)
    add("sensor", "remaining_time", p.int("mc_remaining_time") ?: 0)
    val liveLayers = p.str("gcode_state")?.uppercase() in setOf("RUNNING", "PAUSE")
    val progress = p.int("mc_percent") ?: 0
    add("sensor", "current_layer", p.layerInt("layer_num", liveLayers, progress) ?: 0)
    add("sensor", "total_layers", p.layerInt("total_layer_num", liveLayers, progress) ?: 0)
    add("sensor", "subtask_name", p.str("subtask_name")?.takeIf { it.isNotBlank() })
    add("sensor", "gcode_file", p.str("gcode_file"))
    add("sensor", "printer_name", c.name.ifBlank { c.model })
    if (h3c) {
        add("sensor", "nozzle_diameter", mounted?.str("diameter"))
        add("sensor", "nozzle_type", toolKind(mounted?.str("type")))
    } else {
        p.str("nozzle_diameter")?.let { add("sensor", "nozzle_diameter", it) }
        p.str("nozzle_type")?.let { add("sensor", "nozzle_type", nozzleTypeName(it)) }
    }
    p.str("wifi_signal")?.let { add("sensor", "wifi_signal", it.removeSuffix("dBm")) }
    add("sensor", "ip_address", c.ip)
    add("sensor", "serial", c.serial)
    p.str("sdcard")?.let { add("sensor", "sdcard_status", if (it == "true") "normal" else "missing") }
    if (job != null) {
        add("image", "cover_image", job.key, uid = "cover_image")
        if (job.pick != null) add("image", "pick_image", job.key, uid = "pick_image")
        // Always there with a job, blank without a view from above, so a later job can't keep the previous one's.
        add("image", "top_image", if (job.top != null) job.key else "", uid = "top_image")
        add("sensor", "printable_objects", job.objects.size, buildJsonObject {
            putJsonObject("objects") { job.objects.forEach { (k, v) -> put("$k", v) } }
            job.weightGrams?.let { put("weight_g", it) }
            job.lengthMeters?.let { put("length_m", it) }
        })
        job.weightGrams?.let { add("sensor", "print_weight", it) }
        job.lengthMeters?.let { add("sensor", "print_length", it) }
    }
    val skipped = (p["s_obj"] as? JsonArray).orEmpty()
    add("sensor", "skipped_objects", skipped.size, buildJsonObject { put("objects", JsonArray(skipped)) })

    // AMS units and the external spool.
    val ams = p.o("ams")
    val trayNow = ams?.str("tray_now")
    val source = mounted?.int("snow")?.takeIf { it in 0..65535 && !it.emptyInput() }
    val virtualSlots = p.a("vir_slot").orEmpty().filterIsInstance<JsonObject>()
    var htFallback = 0
    val modules = ((r.o("info") ?: p.o("info"))?.get("module") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    (ams?.get("ams") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.forEachIndexed { amsIndex, a ->
        val ai = a.int("id") ?: 0
        val dev = "ams$ai"
        val trays = (a["tray"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val amsModule = modules.firstOrNull {
            val name = it.str("name").orEmpty().lowercase()
            name == "ams/$ai" || name == "ams$ai" || name == "ams_f1/$ai" || name == "ams_f1_$ai" || name == "n3f/$ai" || name == "n3s/$ai" || name == "ams_${ai + 1}"
        }
        // The first name the module really gives: a blank one must not hide the others.
        val amsProduct = listOfNotNull(amsModule?.str("product_name"), amsModule?.str("project_name"), amsModule?.str("name")).firstOrNull { it.isNotBlank() }.orEmpty()
        val deviceModel = if (h3c && ai == 32) "AMS 3H" else amsModel(ai, a, amsModule?.str("hw_ver").orEmpty(), amsProduct, trays.size)
        val isHt = deviceModel == "AMS HT"
        val htId = if (isHt) ai.takeIf { it >= 128 } ?: (128 + htFallback++) else ai
        (ams?.flag("power_on_flag") ?: a.flag("startup_read_option"))?.let { add("switch", "ams_read_on_startup", if (it) "on" else "off", device = dev, uid = "AMS_${amsIndex + 1}_ams_read_on_startup", deviceModel = deviceModel) }
        (ams?.flag("insert_flag") ?: a.flag("tray_read_option"))?.let { add("switch", "ams_read_on_insertion", if (it) "on" else "off", device = dev, uid = "AMS_${amsIndex + 1}_ams_read_on_insertion", deviceModel = deviceModel) }
        (ams?.flag("calibrate_remain_flag") ?: a.flag("calibrate_remain_flag"))?.let { add("switch", "ams_remaining_estimation", if (it) "on" else "off", device = dev, uid = "AMS_${amsIndex + 1}_ams_remaining_estimation", deviceModel = deviceModel) }
        a.int("humidity")?.let { add("sensor", "humidity_index", 6 - it, device = dev, uid = "AMS_${amsIndex + 1}_humidity_index", deviceModel = deviceModel) }
        a.int("humidity_raw")?.let { add("sensor", "humidity", it, device = dev, uid = "AMS_${amsIndex + 1}_humidity", deviceModel = deviceModel) }
        a.dbl("temp")?.let { add("sensor", "ams_temp", it, device = dev, uid = "AMS_${amsIndex + 1}_temperature", deviceModel = deviceModel) }
        val isDual = (extruderInfo != null && extruderInfo.size > 1) || isDualNozzleModel(c.model)
        if (isDual) {
            val infoHex = a.str("info")?.removePrefix("0x")?.removePrefix("0X")?.toLongOrNull(16)
            val nozzleNibble = infoHex?.let { ((it shr 8) and 0xFL).toInt() }
            val connectedNozzle = when (nozzleNibble) {
                0 -> "right"
                1 -> "left"
                0xE -> "track_switch"
                else -> if (amsIndex == 0) "left" else if (amsIndex == 1) "right" else null
            }
            if (connectedNozzle != null) {
                add("sensor", "connected_nozzle", connectedNozzle, device = dev, uid = "AMS_${amsIndex + 1}_connected_nozzle", deviceModel = deviceModel)
            }
        }
        if (deviceModel == "AMS 2 Pro" || deviceModel == "AMS HT") {
            // What the firmware sends: dry_time (minutes left), dry_setting, and the drying stage in bits 4-7 of info
            // (1 checking, 2 drying, 3 cooling). They decide alone when present: deltas merge, so an older field
            // the firmware no longer repeats (is_drying, a status) must not keep the unit "drying".
            val infoCode = a.str("info")?.let { it.removePrefix("0x").removePrefix("0X").toLongOrNull(16) }?.let { ((it shr 4) and 0xFL).toInt() }
            val dryTime = a.dbl("dry_time")?.takeIf { it.isFinite() }?.coerceAtLeast(0.0) // below zero is no timer: idle
            val drySetting = a.o("dry_setting")
            val status = listOfNotNull(a.str("drying_status"), a.str("_dry_status"), a.str("dry_status")).firstOrNull { it.isNotBlank() }?.lowercase()
            val isDrying = when {
                infoCode in 1..3 -> true
                dryTime != null -> dryTime > 0.0
                a["is_drying"] != null || status != null -> a.flag("is_drying") == true || status in DRYING_STATUS_ACTIVE || status?.toDoubleOrNull()?.toInt() in 1..3
                else -> null // a setting alone doesn't say whether it is drying: unknown must not read as "off"
            }
            if (isDrying != null) {
                add("binary_sensor", "drying", if (isDrying) "on" else "off", device = dev, uid = "AMS_${amsIndex + 1}_drying", deviceModel = deviceModel)
            }
            (dryTime ?: a.dbl("remain_time"))?.let { add("sensor", "remaining_drying_time", it / 60.0, device = dev, uid = "AMS_${amsIndex + 1}_remaining_drying_time", deviceModel = deviceModel) }
            // An idle unit reports -1 for its setting: no target, whatever an older field still says.
            val setTemp = drySetting?.dbl("dry_temperature")
            val targetTemp = if (setTemp != null && setTemp < 0.0) 0.0 else setTemp?.takeIf { it > 0.0 } ?: a.dbl("target_temp") ?: a.dbl("drying_temp") ?: setTemp
            targetTemp?.let { add("sensor", "drying_target_temp", it, device = dev, uid = "AMS_${amsIndex + 1}_drying_target_temp", deviceModel = deviceModel) }
        }
        val rack = deviceModel == "AMS 3H"
        if (rack) {
            val zones = a.a("zone_info").orEmpty().filterIsInstance<JsonObject>()
            add("sensor", "rack_zones", zones.size, buildJsonObject {
                put("zones", JsonArray(zones.map { zone ->
                    JsonObject(zone.filterKeys { it in setOf("zone_id", "zone_slots", "humidity_raw", "temp", "dry_time") })
                }))
            }, dev, "AMS_${amsIndex + 1}_zones", deviceModel, ai)
        }
        val count = when { rack -> 9; isHt -> 1; else -> 4 }
        (0 until count).forEach { ti ->
            val t = trays.firstOrNull { it.int("id") == ti } ?: JsonObject(emptyMap())
            val type = t.str("tray_type").orEmpty()
            val name = t.str("tray_sub_brands")?.takeIf { it.isNotBlank() }?.let { if (it.startsWith(type)) "Bambu $it" else it } ?: type
            val active = when {
                h3c && source != null -> source == (ai shl 8) + ti
                h3c -> rack && mounted?.int("addr_id") == ti && trayNow == ti.toString() && mounted.int("snow") == null
                isHt -> htId.toString() == trayNow
                else -> (ai * 4 + ti).toString() == trayNow
            }
            add("sensor", "tray", if (type.isEmpty()) "Empty" else name, trayAttrs(t, name, active, ti + 1), dev, "AMS_${amsIndex + 1}_tray_${ti + 1}", deviceModel, htId)
        }
    }
    if (h3c) {
        // External inputs run backwards from 255. An unused input is not a loaded spool.
        // Register every input up front so a later load can appear without reconnecting.
        for (id in 255 downTo 247) {
            val t = virtualSlots.firstOrNull { it.int("id") == id } ?: JsonObject(emptyMap())
            val type = t.str("tray_type")?.takeUnless { it.isBlank() || it == "Empty" }.orEmpty()
            val name = t.str("tray_sub_brands")?.takeIf { it.isNotBlank() } ?: type
            val attr = trayAttrs(t, name, source == (id shl 8), 0)
            add("sensor", "external_spool", if (type.isEmpty()) "Empty" else name, JsonObject(attr + ("external_id" to JsonPrimitive(id))),
                uid = "tool_${256 - id}_external_spool")
        }
    } else if (virtualSlots.isNotEmpty()) {
        virtualSlots.sortedBy { it.str("id")?.toIntOrNull() ?: it.int("id") ?: 0 }.forEach { t ->
            val id = t.str("id")?.toIntOrNull() ?: t.int("id") ?: 254
            val type = t.str("tray_type").orEmpty()
            val name = t.str("tray_sub_brands")?.takeIf { it.isNotBlank() } ?: type
            val isExt2 = id == 255
            val dev = if (isExt2) "ext2" else "ext"
            val uid = if (isExt2) "ExternalSpool2_external_spool" else "ExternalSpool_external_spool"
            add("sensor", "external_spool", if (type.isEmpty()) "Empty" else name, trayAttrs(t, name, trayNow == id.toString(), 0), dev, uid)
        }
    } else {
        p.o("vt_tray")?.let { t ->
            val type = t.str("tray_type").orEmpty()
            val name = t.str("tray_sub_brands")?.takeIf { it.isNotBlank() } ?: type
            add("sensor", "external_spool", if (type.isEmpty()) "Empty" else name, trayAttrs(t, name, trayNow == "254", 0), "ext", "ExternalSpool_external_spool")
        }
    }
    return out
}

private fun trayAttrs(t: JsonObject, name: String, active: Boolean, slot: Int) = buildJsonObject {
    val color = t.str("tray_color") ?: "00000000"
    if (slot > 0) put("slot", slot)
    put("active", active); put("color", "#$color"); putJsonArray("cols") { add(JsonPrimitive("#$color")) }
    put("empty", t.str("tray_type").isNullOrEmpty()); put("name", name); put("type", t.str("tray_type").orEmpty())
    put("remain", t.int("remain") ?: -1); put("nozzle_temp_min", t.str("nozzle_temp_min")); put("nozzle_temp_max", t.str("nozzle_temp_max"))
    put("filament_id", t.str("tray_info_idx")); put("tag_uid", t.str("tag_uid"))
}

/** The current job's 3MF, read from the printer's storage: plate picture, pick map and parts. */
/** Looks for a job's 3MF before giving up until the job changes. */
internal const val JOB_LOOKUPS = 3
/** Job files up to this size are fetched whole for the 3D preview; larger ones entry by entry. */
internal const val WHOLE_PREVIEW_3MF_BYTES = 4L * 1024 * 1024

/** The running job's pictures and slice metadata: [cover] the plate as Bambu Studio draws it, [pick] its parts painted by id, [top] the plate seen from above. */
class LanJob(
    val key: String,
    val cover: ByteArray?,
    val pick: ByteArray?,
    val objects: Map<Int, String>,
    val top: ByteArray? = null,
    val weightGrams: Double? = null,
    val lengthMeters: Double? = null,
    val path: String? = null,
    val size: Long = 0L,
) {
    /** The job and the file found for it: what a mesh read from it belongs to. */
    val file get() = "$key|$path|$size"
}

data class LanRow(val device: String, val domain: String, val key: String, val uid: String, val id: String, val deviceModel: String = "", val trayAmsId: Int? = null)

private fun printCommand(sequenceId: String, command: String, fields: JsonObject = JsonObject(emptyMap())) = buildJsonObject {
    put("print", JsonObject(buildJsonObject { put("sequence_id", sequenceId); put("command", command) } + fields))
}

fun calibrationCommand(sequenceId: String, option: Int) = printCommand(sequenceId, "calibration", buildJsonObject { put("option", option) })

/**
 * Sets what an AMS tray (or the external spool) holds, as Bambu Studio does. [amsId] is the unit (0-3, 128+ for AMS HT,
 * 255 for the external spool); [slot] the tray in it (0 for an AMS HT and the external spool); [trayId] is the slot
 * again, except the external spool's 254. [color] is "RRGGBB".
 */
fun amsFilamentSettingCommand(sequenceId: String, amsId: Int, slot: Int, trayId: Int, f: FilamentPreset, color: String) =
    printCommand(sequenceId, "ams_filament_setting", buildJsonObject {
        put("ams_id", amsId); put("slot_id", slot); put("tray_id", trayId)
        put("tray_info_idx", f.id); put("tray_type", f.type); put("tray_color", color.uppercase().removePrefix("#").take(6).padEnd(6, '0') + "FF")
        put("nozzle_temp_min", f.min); put("nozzle_temp_max", f.max); put("setting_id", f.settingId)
    })

/** Bambu filament profiles (ids as in Bambu Studio), what Pandy offers when editing a tray. */
data class FilamentPreset(val name: String, val type: String, val id: String, val settingId: String, val min: Int, val max: Int)

val FILAMENT_PRESETS = listOf(
    FilamentPreset("Generic PLA", "PLA", "GFL99", "GFSL99_00", 190, 240),
    FilamentPreset("Generic PLA Silk", "PLA", "GFL96", "GFSL99_01", 190, 240),
    FilamentPreset("Generic PLA-CF", "PLA-CF", "GFL98", "GFSL98", 190, 240),
    FilamentPreset("Generic PETG", "PETG", "GFG99", "GFSG99", 220, 270),
    FilamentPreset("Generic PETG-CF", "PETG-CF", "GFG98", "GFSG50", 240, 270),
    FilamentPreset("Generic ABS", "ABS", "GFB99", "GFSB99", 240, 280),
    FilamentPreset("Generic ASA", "ASA", "GFB98", "GFSB98_00", 240, 280),
    FilamentPreset("Generic PC", "PC", "GFC99", "GFSC99_01", 260, 290),
    FilamentPreset("Generic PVA", "PVA", "GFS99", "GFSS99_00", 190, 240),
    FilamentPreset("Generic HIPS", "HIPS", "GFS98", "GFSS98_00", 220, 270),
    FilamentPreset("Bambu TPU 95A", "TPU", "GFU01", "GFSU00", 200, 250),
    FilamentPreset("Bambu PA-CF", "PA-CF", "GFN03", "GFSN00", 260, 300),
    FilamentPreset("Generic PPA-CF", "PPA-CF", "GFN97", "GFSN97_00", 280, 320),
)

fun xcamCommand(sequenceId: String, module: String, enabled: Boolean, printHalt: Boolean) = buildJsonObject {
    putJsonObject("xcam") {
        put("sequence_id", sequenceId); put("command", "xcam_control_set"); put("module_name", module)
        put("control", enabled); put("enable", enabled); put("print_halt", printHalt)
    }
}

fun printOptionCommand(sequenceId: String, option: String, enabled: Boolean) = printCommand(sequenceId, "print_option", buildJsonObject {
    put(option, enabled)
    if (option == "auto_recovery") put("option", if (enabled) 1 else 0)
    if (option == "nozzle_blob_detect") put("nozzle_blob_detect_v2", if (enabled) 1 else 0)
})

fun printCacheCommand(sequenceId: String, enable: Boolean) = systemCommand(sequenceId, "print_cache_set", buildJsonObject {
    put("config", enable)
})

fun systemCommand(sequenceId: String, command: String, fields: JsonObject = JsonObject(emptyMap())) = buildJsonObject {
    put("system", JsonObject(buildJsonObject { put("sequence_id", sequenceId); put("command", command) } + fields))
}

fun doorStatCommand(sequenceId: String, config: Int) = systemCommand(sequenceId, "set_door_stat", buildJsonObject {
    put("config", config)
})

fun amsUserSettingCommand(sequenceId: String, amsId: Int, startup: Boolean, insertion: Boolean, remaining: Boolean) =
    printCommand(sequenceId, "ams_user_setting", buildJsonObject {
        put("ams_id", amsId); put("startup_read_option", startup); put("tray_read_option", insertion); put("calibrate_remain_flag", remaining)
    })

private val DRYING_STATUS_ACTIVE = setOf("drying", "checking", "cooling")

fun amsDryingCommand(sequenceId: String, amsId: Int, temp: Int, durationHours: Int, rotateTray: Boolean) =
    printCommand(sequenceId, "ams_filament_drying", buildJsonObject {
        put("ams_id", amsId); put("mode", 1); put("filament", ""); put("temp", temp)
        put("duration", durationHours); put("humidity", 0); put("rotate_tray", rotateTray)
        put("cooling_temp", 45); put("close_power_conflict", false)
    })

fun amsStopDryingCommand(sequenceId: String, amsId: Int) =
    printCommand(sequenceId, "ams_filament_drying", buildJsonObject {
        put("ams_id", amsId); put("mode", 0); put("filament", ""); put("temp", 0)
        put("duration", 0); put("humidity", 0); put("rotate_tray", false)
        put("cooling_temp", 0); put("close_power_conflict", false)
    })

private fun amsModel(ai: Int, a: JsonObject, modHw: String, modName: String, traysCount: Int): String {
    val modelOrType = "${a.str("model").orEmpty()} ${a.str("type").orEmpty()}"
    val hw = "${a.str("hw_version").orEmpty()} ${a.str("hw").orEmpty()} $modHw"
    val isLite = modelOrType.contains("Lite", true) || modName.contains("ams_f1", true) || modName.contains("Lite", true)
    val isHt = ai >= 128 || modelOrType.contains("HT", true) || modelOrType.contains("N3S", true) || hw.contains("N3S", true) || modName.contains("N3S", true)
    val isAms2 = !isHt && !isLite && (modelOrType.contains("2 Pro", true) || modelOrType.contains("N3F", true) || modelOrType.contains("AMS 2", true) ||
        hw.contains("N3F", true) || modName.contains("2 Pro", true) || modName.contains("AMS 2", true) || modName.contains("n3f", true))
    return when {
        isHt -> "AMS HT"
        isAms2 -> "AMS 2 Pro"
        isLite -> "AMS Lite"
        else -> "AMS"
    }
}

/** The printer reached directly, presented as a small Home Assistant (see the file comment). */
/**
 * [strict]: fail if the printer doesn't answer (when it's being set up); otherwise an unreachable printer just shows as
 * offline while the connection keeps retrying, as Handy shows it.
 */
class DirectPrinter(
    val config: LanConfig,
    private val strict: Boolean = false,
    private val linkFactory: (LanConfig) -> LanLink = ::lanLink,
    private val storageFactory: (LanConfig) -> PrinterStorage = ::printerStorage,
    private val jpegStream: suspend (LanConfig, (ByteArray) -> Unit) -> Unit = ::lanJpegStream,
    /** Wait between looks for a job's picture that was not found. */
    private val jobRetryMs: Long = 30_000,
    private val meshReadMs: Long = 60_000,
) : HaBackend, PrinterFiles {
    override val base = "lan://${config.ip}"
    private var report = JsonObject(emptyMap())
    private var rows: List<LanRow> = emptyList()
    private var link: LanLink? = null
    private var seq = 0
    private var lastReport = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun entities() = lanEntities(config, report, Clock.System.now().toEpochMilliseconds() - lastReport < 60_000 && link != null, job)

    // ---------- The printer's storage (FTPS) ----------

    private val storage by lazy { storageFactory(config) }
    // Written by the job lookup and the mesh reader on background threads, read by the screens.
    @kotlin.concurrent.Volatile private var job: LanJob? = null
    /** The mesh read from the job's file, or that it has none. Kept while later looks find the same file; a file found later is read afresh. */
    private class JobMesh(val file: String, val found: Boolean, val mesh: PreviewMesh?)
    @kotlin.concurrent.Volatile private var jobMesh: JobMesh? = null
    private fun jobMeshNow(): JobMesh? {
        val j = job ?: return null
        return jobMesh?.takeIf { it.file == j.file }
    }
    val currentMesh: PreviewMesh? get() = jobMeshNow()?.mesh
    /** The running job's filament use as its file states it, for when Home Assistant has none or another print's. */
    val jobWeightGrams: Double? get() = job?.weightGrams
    val jobLengthMeters: Double? get() = job?.lengthMeters
    /** The job has no 3D model to show: its file was read and has none, or the looks for the file have ended without one. */
    val jobMeshUnavailable: Boolean get() = jobMeshNow()?.let { it.mesh == null && (it.found || jobMisses >= JOB_LOOKUPS) } == true
    private var jobLoading: String? = null
    private var jobMissAt = 0L
    @kotlin.concurrent.Volatile private var jobMisses = 0
    private var jobState: String? = null

    /** Lazily reads and parses the active job's 3D preview geometry off the main thread, caching hits and misses. */
    suspend fun loadJobMesh(plate: Int?): PreviewMesh? {
        val j = job ?: return null
        jobMesh?.takeIf { it.file == j.file }?.let { return it.mesh }
        val p = j.path
        if (p == null || j.size > MAX_PREVIEW_3MF_BYTES) { jobMesh = JobMesh(j.file, p != null, null); return null }
        // A model's geometry is most of a small file, and every ranged read is a session of its own on the printer's file
        // service, which a printing printer answers slowly: a small file is fetched once, whole. A read that doesn't end
        // is given up on without being remembered, so the preview can be asked for again.
        var timedOut = false
        val parsed = try {
            kotlinx.coroutines.withTimeout(meshReadMs) {
                kotlinx.coroutines.withContext(Dispatchers.Default) {
                    if (j.size <= WHOLE_PREVIEW_3MF_BYTES) readPreviewMesh(storage.read(p), plate)
                    else readPreviewMesh(j.size, plate) { o, l -> storage.read(p, o, l) }
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            timedOut = true; null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e // the screen was left: nothing learnt about the file
        } catch (e: Exception) {
            null // a file that can't be read or isn't a model: remembered, as before
        }
        if (timedOut) return null
        jobMesh = JobMesh(j.file, true, parsed)
        return parsed
    }

    /** When the job changes, finds its 3MF on the printer (as the integration does) and reads its picture and parts. */
    private fun checkJob() {
        val p = report.o("print") ?: return // checkJob runs on a print status report
        val task = p.str("subtask_name").orEmpty()
        val gcode = p.str("gcode_file").orEmpty()
        val key = "$task|$gcode"
        val now = Clock.System.now().toEpochMilliseconds()
        // Found, or being looked for; a miss is retried twice, 30 s apart (the printer can be busy just as a print starts),
        // then left until the job or the print's state changes (a reprint of the same file, a printer back after a restart).
        // Each look is a few FTPS logins, and a job with no 3MF (a calibration, a G-code file) would otherwise be looked
        // for all day, by every phone, until the printer's small file service stops answering.
        val state = p.str("gcode_state")
        if (key != job?.key || state != jobState) jobMisses = 0
        jobState = state
        if ((key == job?.key && (job?.cover != null || jobMisses >= JOB_LOOKUPS || now - jobMissAt < jobRetryMs)) || key == jobLoading || (task.isEmpty() && gcode.isEmpty())) return
        jobLoading = key
        scope.launch {
            val found = runCatching { findJobFile(task, gcode) }.getOrNull()
            val plate = Regex("""plate_(\d+)\.gcode""").find(gcode)?.groupValues?.get(1)?.toIntOrNull()
            val imgPlate = plate ?: 1
            val result = if (found == null) LanJob(key, null, null, emptyMap()) else {
                val (path, size) = found
                suspend fun entry(vararg names: String) = runCatching {
                    zipEntry(size, names.map { Regex(it, RegexOption.IGNORE_CASE) }) { o, l -> storage.read(path, o, l) }?.second
                }.getOrNull()
                val plateInfo = entry(".*Metadata/slice_info\\.config", "Metadata/slice_info\\.config")?.decodeToString()?.let { slicePlateInfo(it, plate) }
                LanJob(
                    key,
                    entry(".*Metadata/plate_$imgPlate\\.png", "Metadata/plate_$imgPlate\\.png", ".*Metadata/plate_\\d+\\.png", "Metadata/.*\\.png"),
                    entry(".*Metadata/pick_$imgPlate\\.png", "Metadata/pick_$imgPlate\\.png"),
                    plateInfo?.objects.orEmpty(),
                    entry(".*Metadata/top_$imgPlate\\.png", "Metadata/top_$imgPlate\\.png"),
                    plateInfo?.weightGrams,
                    plateInfo?.lengthMeters,
                    path,
                    size,
                )
            }
            if (jobLoading != key) return@launch // a newer job is being looked for; this result is stale
            job = result
            // A retry must list the folders again: the file may have arrived since.
            if (result.cover == null) {
                jobMissAt = Clock.System.now().toEpochMilliseconds(); jobMisses++
                listings.remove("/cache"); listings.remove("/")
                UploadRootCache.get(config.serial)?.let { listings.remove(it) }
            }
            jobLoading = null
            onReport?.invoke()
        }
    }

    private suspend fun findJobFile(task: String, gcode: String): Pair<String, Long>? {
        val names = buildSet {
            val variants = listOf(task, task.replace(' ', '_'), task.replace('_', ' '))
            for (t in variants) {
                if (t.isNotBlank()) {
                    if (t.endsWith(".3mf", ignoreCase = true)) add(t)
                    else { add("$t.3mf"); add("$t.gcode.3mf") }
                }
            }
            val g = gcode.substringAfterLast('/')
            if (g.isNotBlank() && g != task && !g.startsWith("plate_")) {
                if (g.endsWith(".3mf", ignoreCase = true)) add(g)
                else { add("$g.3mf"); add("$g.gcode.3mf") }
            }
        }
        val extraRoot = UploadRootCache.get(config.serial)?.takeIf { it != "/cache" && it != "/" }
        val dirs = buildList {
            add("/cache/" to listCachedOrMissing("/cache"))
            add("/" to listCached("/"))
            if (extraRoot != null) add("${extraRoot.trimEnd('/')}/" to listCachedOrMissing(extraRoot))
        }
        // An exact-case name wins over a case-insensitive one, and an earlier variant over a later one: a printer holding
        // both "Part.3mf" and "part.3mf" must give the file the print was started from (its object ids feed Skip Parts).
        for (exact in listOf(true, false)) for (n in names) for ((d, files) in dirs)
            files.firstOrNull { if (exact) it.name == n else it.name.equals(n, ignoreCase = true) }?.let { return d + it.name to it.size }
        if (task.isEmpty()) dirs.flatMap { (d, f) -> f.filter { it.name.endsWith(".3mf", ignoreCase = true) }.map { d + it.name to it } }.maxByOrNull { it.second.modified }?.let { return it.first to it.second.size }
        return null
    }

    /** Print files on the printer, as the integration's print_history API lists cached prints (newest first). */
    private suspend fun historyJson(): String {
        listings.clear() // a fresh look when the list is opened
        val extraRoot = UploadRootCache.get(config.serial)?.takeIf { it != "/cache" && it != "/" }
        val roots = buildList {
            add("" to listCached("/"))
            add("cache/" to listCachedOrMissing("/cache"))
            if (extraRoot != null) add("${extraRoot.trim('/')}/" to listCachedOrMissing(extraRoot))
        }
        val files = roots.flatMap { (d, l) -> l.filter { !it.dir && it.name.endsWith(".3mf") }.map { d to it } }
            .sortedByDescending { it.second.modified }
        return buildJsonObject {
            putJsonArray("files") {
                files.forEach { (d, f) ->
                    add(buildJsonObject {
                        put("filename", f.name); put("path", "${config.serial}/prints/$d${f.name}"); put("size", f.size); put("modified", f.modified)
                        put("thumbnail_path", "${config.serial}/prints/$d${f.name}.png")
                    })
                }
            }
        }.toString()
    }

    private suspend fun videosJson(): String {
        // Printers with no recorded timelapse may not create the directory yet.
        val files = try { storage.list("/timelapse") } catch (e: PrinterStorageException) {
            if (e.code == 550) emptyList() else throw e
        }.filter { !it.dir && it.name.endsWith(".mp4") }.sortedByDescending { it.modified }
        return buildJsonObject {
            putJsonArray("videos") {
                files.forEach { f ->
                    add(buildJsonObject {
                        put("filename", f.name); put("path", "${config.serial}/timelapse/${f.name}"); put("size", f.size); put("modified", f.modified)
                        put("thumbnail_path", "${config.serial}/timelapse/thumbnail/${f.name.removeSuffix(".mp4")}.jpg")
                    })
                }
            }
        }.toString()
    }

    /** "SERIAL/prints/cache/x.3mf" → "/cache/x.3mf"; "SERIAL/timelapse/…" → "/timelapse/…". */
    private fun printerPath(cachePath: String): String {
        val rel = cachePath.substringAfter('/')
        return "/" + if (rel.startsWith("prints/")) rel.removePrefix("prints/") else rel
    }

    private val thumbs = mutableMapOf<String, ByteArray>()
    private val missing = mutableSetOf<String>()
    private val listings = mutableMapOf<String, Pair<Long, List<FileEntry>>>()

    /** Directory listings, reused for 30 s (a screen of thumbnails would otherwise list the folder once each). */
    private suspend fun listCached(dir: String): List<FileEntry> {
        val now = Clock.System.now().toEpochMilliseconds()
        listings[dir]?.takeIf { now - it.first < 30_000 }?.let { return it.second }
        return storage.list(dir).also { listings[dir] = now to it } // a failure is not cached and not hidden: it must not look like an empty folder
    }

    /** The printer's `/cache` folder does not exist until it has cached a print: that (550) is an empty list, nothing else is. */
    private suspend fun listCachedOrMissing(dir: String): List<FileEntry> =
        try { listCached(dir) } catch (e: PrinterStorageException) {
            if (e.code != 550) throw e
            emptyList<FileEntry>().also { listings[dir] = Clock.System.now().toEpochMilliseconds() to it }
        }

    private suspend fun sizeOf(path: String) =
        listCached(path.substringBeforeLast('/').ifEmpty { "/" }).firstOrNull { it.name == path.substringAfterLast('/') }?.size
            ?: throw ApiException("Not on the printer any more")

    /** A file the screens ask Home Assistant's file cache for, read from the printer instead. */
    private suspend fun cachedFile(cachePath: String): ByteArray {
        thumbs[cachePath]?.let { return it }
        if (cachePath in missing) throw ApiException("No picture in that file")
        val out = when {
            cachePath.endsWith(".3mf.png") -> {
                val path = printerPath(cachePath.removeSuffix(".png"))
                zipEntry(sizeOf(path), listOf(Regex("Metadata/plate_1\\.png"), Regex("Metadata/plate_\\d+\\.png"), Regex("Metadata/.*\\.png"))) { o, l -> storage.read(path, o, l) }?.second
                    ?: run { missing += cachePath; throw ApiException("No picture in that file") } // files sliced on the command line have none
            }
            cachePath.endsWith(".3mf.slice_info.config") || cachePath.endsWith(".slice_info.config") -> {
                val path = printerPath(cachePath.removeSuffix(".slice_info.config") + if (cachePath.endsWith(".3mf.slice_info.config")) "" else ".3mf")
                zipEntry(sizeOf(path), listOf(Regex("Metadata/slice_info\\.config"))) { o, l -> storage.read(path, o, l) }?.second ?: throw ApiException("No slice info")
            }
            else -> storage.read(printerPath(cachePath))
        }
        if (out.size < 2_000_000) thumbs[cachePath] = out
        return out
    }

    /** A timelapse copied to the phone, for the player. */
    suspend fun localVideo(cachePath: String): String = cacheFile(cachePath.substringAfterLast('/'), storage.read(printerPath(cachePath)))

    /** Puts a print file on the printer for [print_project_file] and returns its path there. */
    suspend fun upload(name: String, data: ByteArray, progress: (Float) -> Unit = {}): String =
        storage.uploadPrint(config.serial, name, data, progress, usbCache = config.model == "P2S")

    /** The printer's firmware version, from its get_version answer (the "ota" module). */
    private fun firmware(): String? = (report.o("info")?.get("module") as? JsonArray)?.mapNotNull { it as? JsonObject }
        ?.firstOrNull { it.str("name") == "ota" }?.str("sw_ver")

    /** Devices in the registry last handed out; when the printer reports a different set (an AMS appeared), the stream restarts. */
    private var registered = emptySet<String>()

    private fun registries(): Pair<JsonArray, JsonArray> {
        val ents = entities()
        rows = ents.map { it.first }
        registered = rows.map { it.device }.toSet()
        val devices = buildJsonArray {
            fun d(id: String, model: String, ident: String, via: String?) = add(buildJsonObject {
                put("id", "${config.serial}_$id"); put("name", if (via == null) config.model else model); put("model", model)
                put("via_device_id", via?.let { "${config.serial}_$it" }); put("name_by_user", JsonNull)
                put("sw_version", if (via == null) firmware() else null)
                putJsonArray("identifiers") { add(buildJsonArray { add(JsonPrimitive("bambu_lab")); add(JsonPrimitive(ident)) }) }
            })
            d("printer", config.model, config.serial, null)
            rows.map { it.device }.distinct().filter { it.startsWith("ams") }.forEach { amsDevice ->
                d(amsDevice, rows.firstOrNull { it.device == amsDevice && it.deviceModel.isNotBlank() }?.deviceModel ?: "AMS", "${config.serial}_$amsDevice", "printer")
            }
            if (rows.any { it.device == "ext" }) d("ext", "External Spool", "${config.serial}_ExternalSpool", "printer")
            if (rows.any { it.device == "ext2" }) d("ext2", "External Spool", "${config.serial}_ExternalSpool2", "printer")
        }
        val registry = buildJsonArray {
            rows.forEach { r ->
                add(buildJsonObject {
                    put("entity_id", r.id); put("device_id", "${config.serial}_${r.device}"); put("platform", "bambu_lab")
                    put("translation_key", r.key); put("unique_id", "${config.serial}_${r.uid}"); put("disabled_by", JsonNull)
                })
            }
        }
        return devices to registry
    }

    /** Waits (up to 15 s) for the printer's first full report, so the registry lists the AMS and spools it has. */
    /** The printer's first status report since connecting; a failed attempt is replaced on the next one, so it is never failed for good. */
    @kotlin.concurrent.Volatile private var firstReport = CompletableDeferred<Unit>()
    /** The current connection attempt has had a status report (cleared when an attempt starts or the printer stops). */
    @kotlin.concurrent.Volatile private var reported = false
    private var running: Job? = null
    private var onReport: (() -> Unit)? = null

    private fun ensureRunning() {
        if (running?.isActive == true) return
        running = scope.launch {
            var wait = 1_000L
            while (isActive) {
                // Each attempt has its own signal: a failed one must not stay failed, and a stopped one can't touch the next.
                val first = firstReport.takeUnless { it.isCancelled } ?: CompletableDeferred<Unit>().also { firstReport = it }
                reported = false
                val l = linkFactory(config)
                link = l
                try {
                    l.run(onConnected = {
                        wait = 1_000L
                        publish(buildJsonObject { putJsonObject("pushing") { put("sequence_id", "0"); put("command", "pushall") } })
                        publish(buildJsonObject { putJsonObject("info") { put("sequence_id", "0"); put("command", "get_version") } })
                    }) { text ->
                        val msg = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return@run
                        if (msg.o("print") == null && msg.o("info") == null) return@run
                        report = mergeReport(report, msg, config.model == "H3C")
                        lastReport = Clock.System.now().toEpochMilliseconds()
                        // A late report from a stopped attempt neither marks nor completes the next attempt's signal (they can share it).
                        if (msg.o("print")?.str("command") == "push_status") { if (link === l) { reported = true; first.complete(Unit) }; checkJob() }
                        onReport?.invoke()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e // stopped: leave the signal to the next start
                } catch (e: Exception) {
                    // Whoever waits now hears why; anyone asking during the backoff waits for the next attempt instead.
                    if (!first.isCompleted) { first.completeExceptionally(e); if (firstReport === first) firstReport = CompletableDeferred() }
                } finally { l.close(); if (link === l) link = null; onReport?.invoke() }
                delay(wait)
                wait = (wait * 2).coerceAtMost(30_000L)
            }
        }
    }

    fun stop() {
        running?.cancel(); running = null
        // The next start waits for a report from its own connection, not the one just stopped.
        reported = false
        link = null // commands fail at once instead of reaching a connection that is closing
        if (firstReport.isCompleted) firstReport = CompletableDeferred()
        camJob?.cancel(); camJob = null; frame = null
    }

    override suspend fun ws(commands: List<JsonObject>): List<JsonElement?> {
        ensureRunning()
        return commands.map { c ->
            when (c.s("type")) {
                "config/device_registry/list" -> { awaitFirst(); registries().first }
                "config/entity_registry/list" -> { awaitFirst(); registries().second }
                "camera/stream" -> if (rtspCamera(config.model)) buildJsonObject { put("url", "rtsps://bblp:${config.code}@${config.ip}:322/streaming/live/1#${config.serial}") }
                    else throw ApiException("This printer's camera sends pictures, not video")
                else -> JsonNull
            }
        }
    }

    private suspend fun awaitFirst() {
        try { withTimeout(15_000) { firstReport.await() } }
        catch (e: Exception) {
            if (strict || e.message?.contains("access code") == true) throw ApiException("Couldn't reach the printer at ${config.ip}: ${e.message ?: "no answer"}. Check its IP address and access code, and that LAN mode (with Developer Mode) is on.")
        }
        if (strict && link == null) throw ApiException("The direct printer connection is unavailable")
    }

    override suspend fun stream(subscribe: JsonObject, onEvent: (JsonObject) -> Unit) {
        ensureRunning()
        val changed = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        onReport = { changed.trySend(Unit) }
        changed.trySend(Unit)
        try {
            while (true) {
                changed.receive()
                if (strict && link == null) throw ApiException("The direct printer connection dropped")
                val ents = entities()
                rows = ents.map { it.first }
                if (rows.map { it.device }.toSet() != registered) throw ApiException("The printer's parts changed") // the caller reconnects and re-reads the registry
                onEvent(buildJsonObject { putJsonObject("a") { ents.forEach { (_, e) -> put(e.id, buildJsonObject { put("s", e.state); put("a", e.attrs) }) } } })
                delay(300) // at most ~3 updates a second
            }
        } finally { onReport = null }
    }

    private fun publish(cmd: JsonObject) {
        val l = link ?: throw ApiException("Not connected to the printer")
        l.publish(cmd.toString())
    }

    private fun nextSeq() = "${++seq}"

    private fun printCmd(command: String, extra: JsonObject.() -> JsonObject = { this }) =
        buildJsonObject { put("print", JsonObject(buildJsonObject { put("sequence_id", nextSeq()); put("command", command) }.extra())) }

    private fun gcode(lines: String) = publish(printCmd("gcode_line") { JsonObject(this + ("param" to JsonPrimitive(lines))) })

    private fun rowOf(entityId: String?) = rows.firstOrNull { it.id == entityId }

    /** This printer's connection is up and has sent a status report since it (re)started. */
    override val ready get() = link != null && reported

    /** The row a control names; an entity this printer doesn't have is an error, never a silent no-op. */
    private fun knownRow(entityId: String?) = rowOf(entityId) ?: throw ApiException(UNKNOWN_CONTROL)

    override suspend fun post(path: String, body: String): String {
        if (controlBlocked() && path.startsWith("/api/services/") && !path.endsWith("/update_entity")) throw ApiException(CONTROL_BLOCKED)
        if (path == "/api/bambu_lab/ensure_cache_file") return """{"status":"present"}""" // it's read from the printer, so it's there
        val d = json.parseToJsonElement(body).jsonObject
        val target = d.s("entity_id")
        // A command addressed to another device (one from Home Assistant's registry) is never sent to this printer.
        d.s("device_id")?.let { if (!it.startsWith("${config.serial}_")) throw ApiException(UNKNOWN_CONTROL) }
        // Likewise an entity it doesn't have, also for the controls that don't need the row (light, speed).
        if (path.endsWith("/light/turn_on") || path.endsWith("/light/turn_off") || path.endsWith("/select/select_option")) target?.let { knownRow(it) }
        val service = path.removePrefix("/api/services/")
        if (config.model == "H3C" && service in setOf("bambu_lab/load_filament", "bambu_lab/unload_filament",
                "bambu_lab/set_filament", "bambu_lab/print_project_file", "bambu_lab/start_filament_drying",
                "bambu_lab/stop_filament_drying", "bambu_lab/ams_user_setting", "bambu_lab/select_extruder"))
            throw ApiException("Use Bambu Studio for H3C PrintTool and spool commands")
        when (service) {
            "light/turn_on", "light/turn_off" -> publish(buildJsonObject {
                putJsonObject("system") {
                    put("sequence_id", nextSeq()); put("command", "ledctrl"); put("led_node", "chamber_light")
                    put("led_mode", if (service.endsWith("on")) "on" else "off")
                    put("led_on_time", 500); put("led_off_time", 500); put("loop_times", 0); put("interval_time", 0)
                }
            })
            "number/set_value" -> {
                val v = d.s("value")?.toDoubleOrNull()?.toInt() ?: 0
                val key = knownRow(target).key
                if (key == "target_bed_temperature") setBed(v)
                else gcode("${NOZZLE_TARGETS[key] ?: throw ApiException(UNKNOWN_CONTROL)}S$v\n")
            }
            "select/select_option" -> {
                val lvl = when (d.s("option")) { "silent" -> 1; "sport" -> 3; "ludicrous" -> 4; else -> 2 }
                publish(printCmd("print_speed") { JsonObject(this + ("param" to JsonPrimitive("$lvl"))) })
            }
            "fan/set_percentage", "fan/turn_on", "fan/turn_off" -> {
                val pct = if (service == "fan/turn_off") 0 else d.s("percentage")?.toIntOrNull() ?: 100
                // No entity names the part fan; one the printer doesn't have is an error (it used to turn on the part fan).
                val fan = if (target == null) 1 else FAN_INDEX[knownRow(target).key] ?: throw ApiException(UNKNOWN_CONTROL)
                gcode("M106 P$fan S${(pct * 255 / 100.0).roundToInt()}\n")
            }
            "button/press" -> publish(printCmd(knownRow(target).key.takeIf { it in PRINT_BUTTONS } ?: throw ApiException(UNKNOWN_CONTROL)))
            "bambu_lab/skip_objects" -> {
                val ids = d.s("objects").orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }
                publish(printCmd("skip_objects") { JsonObject(this + ("obj_list" to JsonArray(ids.map { JsonPrimitive(it) }))) })
            }
            "bambu_lab/move_axis" -> {
                val axis = d.s("axis") ?: "X"
                val mm = d.s("distance")?.toIntOrNull() ?: 0
                if (axis == "Home") gcode("G28\n")
                else gcode("M211 S\nM211 X1 Y1 Z1\nM1002 push_ref_mode\nG91 \nG1 $axis$mm.0 F${if (axis == "Z") 900 else 3000}\nM1002 pop_ref_mode\nM211 R\n")
            }
            "bambu_lab/extrude_retract" -> gcode("M83 \nG0 E${if (d.s("type") == "Retract") -10 else 10}.0 F900\n")
            "bambu_lab/select_extruder" -> {
                val idx = d.s("extruder_index")?.toIntOrNull() ?: 0
                publish(printCmd("select_extruder") {
                    JsonObject(this + ("extruder_index" to JsonPrimitive(idx)))
                })
            }
            "bambu_lab/send_command" -> gcode(d.s("command").orEmpty())
            "bambu_lab/unload_filament" -> publish(printCmd("ams_change_filament") {
                JsonObject(this + mapOf("ams_id" to JsonPrimitive(255), "slot_id" to JsonPrimitive(255), "target" to JsonPrimitive(255),
                    "curr_temp" to JsonPrimitive(0), "tar_temp" to JsonPrimitive(0)))
            })
            "bambu_lab/load_filament" -> {
                val (ams, slot) = trayAddress(target)
                val global = if (ams == 254 || ams == 255 || ams >= 128) ams else ams * 4 + slot
                publish(printCmd("ams_change_filament") {
                    JsonObject(this + mapOf("ams_id" to JsonPrimitive(ams), "slot_id" to JsonPrimitive(slot), "target" to JsonPrimitive(global),
                        "curr_temp" to JsonPrimitive(215), "tar_temp" to JsonPrimitive(215)))
                })
            }
            "bambu_lab/set_filament" -> {
                val preset = FILAMENT_PRESETS.firstOrNull { it.id == d.s("filament_id") } ?: throw ApiException("Unknown filament")
                val (ams, slot) = trayAddress(target)
                val external = ams == 254 || ams == 255
                publish(amsFilamentSettingCommand(nextSeq(), if (external) 255 else ams, if (external) 0 else slot, if (external) ams else slot, preset, d.s("color").orEmpty()))
            }
            "bambu_lab/print_project_file" -> {
                val file = d.s("filepath") ?: throw ApiException("No file")
                val options = buildJsonObject {
                    put("param", "Metadata/plate_${d.s("plate") ?: "1"}.gcode")
                    put("url", projectFileUrl(file))
                    put("bed_type", d.s("bed_type") ?: "auto"); put("timelapse", d.s("timelapse") == "true")
                    put("file", file.substringAfterLast('/')); put("md5", ""); put("cfg", "0")
                    // Newer firmware reads these (the start G-code's g29_before_print_flag and extrude_cali_flag);
                    // older firmware reads bed_leveling and flow_cali. Both are sent.
                    put("bed_leveling", d.s("bed_leveling") != "false"); put("auto_bed_leveling", if (d.s("bed_leveling") != "false") 1 else 0)
                    put("flow_cali", d.s("flow_cali") == "true"); put("extrude_cali_flag", if (d.s("flow_cali") == "true") 1 else 0)
                    put("nozzle_offset_cali", 2); put("ams_mapping2", "")
                    put("vibration_cali", false); put("layer_inspect", true); put("use_ams", d.s("use_ams") == "true")
                    if (d.s("use_ams") == "true") putJsonArray("ams_mapping") { d.s("ams_mapping").orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.forEach { add(JsonPrimitive(it)) } }
                    put("subtask_name", file.substringAfterLast('/').removeSuffix(".3mf").removeSuffix(".gcode"))
                    put("profile_id", "0"); put("project_id", "0"); put("subtask_id", "0"); put("task_id", "0")
                }
                publish(printCmd("project_file") {
                    JsonObject(this + options)
                })
            }
            "bambu_lab/calibration" -> {
                var opt = d.s("option")?.toIntOrNull() ?: 0
                if (d.s("nozzle_offset") == "true" || d.s("nozzleOffset") == "true") opt = opt or 16
                publish(calibrationCommand(nextSeq(), opt))
            }
            "bambu_lab/xcam_control_set" -> publish(xcamCommand(nextSeq(), d.s("module_name").orEmpty(), d.s("enable") == "true", d.s("print_halt") == "true"))
            "bambu_lab/print_option" -> {
                val option = listOf("auto_recovery", "auto_switch_filament", "filament_tangle_detect", "nozzle_blob_detect", "air_print_detect", "sound_enable", "prompt_sound")
                    .firstOrNull { d[it] != null } ?: throw ApiException("No print option")
                val enabled = d[option].flagValue() ?: throw ApiException("Invalid print option")
                val mapped = if (option == "prompt_sound") "sound_enable" else option
                publish(printOptionCommand(nextSeq(), mapped, enabled))
            }
            "bambu_lab/print_cache_set" -> publish(printCacheCommand(nextSeq(), d.s("config")?.toBooleanStrictOrNull() ?: (d.s("enable") == "true")))
            "bambu_lab/set_door_stat" -> {
                // This changes a safety setting, so a missing or malformed value must not default to "off".
                val config = d.s("config")?.let { it.toIntOrNull()?.takeIf { v -> v in 0..1 } ?: throw ApiException("Invalid door check value") }
                    ?: (d["enable"].flagValue() ?: throw ApiException("Invalid door check value")).let { if (it) 1 else 0 }
                publish(doorStatCommand(nextSeq(), config))
            }
            "bambu_lab/ams_user_setting" -> publish(amsUserSettingCommand(nextSeq(), d.s("ams_id")?.toIntOrNull() ?: 0,
                d.s("startup_read_option") == "true", d.s("tray_read_option") == "true", d.s("calibrate_remain_flag") == "true"))
            "bambu_lab/start_filament_drying" -> {
                val amsId = d.s("ams_id")?.toIntOrNull() ?: 0
                val temp = (d.s("temp")?.toIntOrNull() ?: 50).coerceIn(45, 85)
                val durationHours = (d.s("duration")?.toIntOrNull() ?: 4).coerceIn(1, 24)
                val rotateTray = d.s("rotate_tray") != "false"
                publish(amsDryingCommand(nextSeq(), amsId, temp, durationHours, rotateTray))
            }
            "bambu_lab/stop_filament_drying" -> {
                val amsId = d.s("ams_id")?.toIntOrNull() ?: 0
                publish(amsStopDryingCommand(nextSeq(), amsId))
            }
            "switch/turn_on", "switch/turn_off" -> {} // live view is always available directly
            "homeassistant/update_entity" -> publish(buildJsonObject { putJsonObject("pushing") { put("sequence_id", nextSeq()); put("command", "pushall") } })
            else -> throw ApiException("Needs Home Assistant")
        }
        return "[]"
    }

    /** A tray row's (AMS unit, slot) as the printer addresses it: the external spool is (254, 0). */
    private fun trayAddress(entityId: String?): Pair<Int, Int> {
        val r = rowOf(entityId) ?: throw ApiException("Unknown tray")
        if (r.device == "ext") return 254 to 0
        if (r.device == "ext2") return 255 to 0
        val (_, t) = Regex("""AMS_(\d+)_tray_(\d+)""").find(r.uid)!!.destructured
        return r.trayAmsId!! to t.toInt() - 1
    }

    // ---------- The printer's files, for the file manager ----------

    override suspend fun listFiles(dir: String): List<FileEntry> = storage.list(dir)

    override suspend fun deleteFile(path: String) { storage.delete(path); listings.clear(); thumbs.clear() }

    override suspend fun get(path: String): String = when {
        path.startsWith("/api/bambu_lab/print_history") -> historyJson()
        path.startsWith("/api/bambu_lab/videos") -> videosJson()
        path.startsWith("/api/bambu_lab/file_cache/") -> cachedFile(path.removePrefix("/api/bambu_lab/file_cache/")).decodeToString()
        else -> throw ApiException(NEEDS_HA)
    }

    // ---------- Camera pictures (P1/A1): one stream kept open while someone is looking ----------

    private var frame: ByteArray? = null
    private var lastAsked = 0L
    private var camJob: Job? = null

    override suspend fun bytes(path: String): ByteArray {
        if (path.startsWith("/api/image_proxy/")) {
            val j = job ?: throw ApiException("No job picture")
            return (if ("pick_image" in path) j.pick else if ("top_image" in path) j.top else j.cover) ?: throw ApiException("No job picture")
        }
        if (path.startsWith("/api/bambu_lab/file_cache/")) return cachedFile(path.removePrefix("/api/bambu_lab/file_cache/"))
        if (!path.startsWith("/api/camera_proxy/")) throw ApiException(NEEDS_HA)
        lastAsked = Clock.System.now().toEpochMilliseconds()
        if (camJob?.isActive != true) camJob = scope.launch {
            val job = coroutineContext[Job]!!
            // Close the camera once nobody has asked for a picture for 15 s.
            launch { while (isActive) { delay(5_000); if (Clock.System.now().toEpochMilliseconds() - lastAsked > 15_000) job.cancel() } }
            while (isActive) {
                runCatching { jpegStream(config) { frame = it } }
                delay(2_000)
            }
        }
        repeat(50) { frame?.let { return it }; delay(200) }
        throw ApiException("The camera didn't send a picture")
    }

    private fun controlBlocked() = report.o("print")?.hexBit("fun", FUN_SIGNED_COMMANDS) ?: false

    /** Firmware that advertises [FUN_MQTT_BED_TEMP] can ignore a raw M140 mid-print, so it gets the command BambuStudio sends. */
    private fun setBed(celsius: Int) =
        if (report.o("print")?.hexBit("fun", FUN_MQTT_BED_TEMP) == true) publish(printCmd("set_bed_temp") { JsonObject(this + ("temp" to JsonPrimitive(celsius))) })
        else gcode("M140 S$celsius\n")

    companion object {
        const val NEEDS_HA = "This needs Home Assistant: Me › Settings › Home Assistant."
        /** The G-code prefix setting each nozzle target (the value and newline follow). */
        private val NOZZLE_TARGETS = mapOf("target_nozzle_temperature" to "M104 ", "target_left_nozzle_temperature" to "M104 T1 ",
            "target_right_nozzle_temperature" to "M104 T0 ")
        /** M106's P index for each fan. */
        private val FAN_INDEX = mapOf("cooling_fan" to 1, "aux_fan" to 2, "chamber_fan" to 3)
        private val PRINT_BUTTONS = setOf("pause", "resume", "stop")
        /** A control the printer doesn't recognise (for example one named by Home Assistant's registry). */
        const val UNKNOWN_CONTROL = "This control isn't available on the printer right now. Try again in a moment."
    }
}

private fun JsonArray?.orEmpty() = this ?: JsonArray(emptyList())
