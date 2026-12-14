package io.github.gccammelli.pandy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** [live]: the websocket stream is up; false while (re)connecting, with the last [error]. */
data class UiState(val on: Boolean = false, val printers: List<Printer>? = null, val live: Boolean = false, val error: String? = null)

/** The longest name Pandy keeps for a printer. */
const val MAX_PRINTER_NAME = 40

/** At most [MAX_PRINTER_NAME] characters, never cutting an emoji or other surrogate pair in half. */
fun String.capPrinterName(): String = take(MAX_PRINTER_NAME).let { if (it.isNotEmpty() && it.last().isHighSurrogate()) it.dropLast(1) else it }

object Repo {
    private lateinit var store: PlatformStorage
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** Where printer state and controls come from: the printer itself (direct mode, the default), Home Assistant, or the demo. */
    var ha: HaBackend? = null
        private set
    /**
     * Print history, files and timelapses: Home Assistant's file cache when it's added (it keeps prints the printer has
     * since deleted), else the printer's own storage in direct mode.
     */
    var extras: HaBackend? = null
        private set
    /** The printer's own files, for the file manager: in direct mode and in the demo. */
    val files: PrinterFiles? get() = if (demo) ha as? PrinterFiles else directBackend
    val state = MutableStateFlow(UiState())
    private var liveJob: Job? = null
    /** Shows print alerts; null where the platform can't (iOS). */
    var notifier: Notifier? = null
    /** Pandy is on screen: the user can see changes, so no alert is needed. */
    var visible = false

    val connected get() = ha != null
    private var token: String? = null
    private var directBackend: DirectPrinter? = null
    val directPrinter: DirectPrinter? get() = directBackend
    /** Home Assistant's token as an HTTP header, for players and downloads that fetch from it directly. */
    fun authHeaders(): Map<String, String> = token?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty()
    val haUrl get() = store.settings.getString("ha_url")
    val demo get() = store.settings.getString("demo") == "true"
    /** Whether the one-time tip about switching model sites (tap the Models tab again) was shown and closed. */
    val modelsTipSeen get() = store.settings.getString("models_tip") == "seen"
    fun seeModelsTip() = store.settings.putString("models_tip", "seen")
    /** "lan" (direct) or "ha". */
    val mode get() = store.settings.getString("mode") ?: if (haUrl != null) "ha" else "lan"
    val direct get() = !demo && mode == "lan"
    val directPrinters: List<LanConfig> get() = runCatching {
        json.parseToJsonElement(store.settings.getString("lan_printers") ?: "[]").jsonArray.mapNotNull { item ->
            val o = item.jsonObject
            val sn = o["serial"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val ip = o["ip"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val code = store.secrets.get("lan_code_$sn") ?: return@mapNotNull null
            LanConfig(ip, sn, code, o["model"]?.jsonPrimitive?.contentOrNull ?: modelName(null, sn), o["name"]?.jsonPrimitive?.contentOrNull ?: "")
        }
    }.getOrDefault(emptyList())
    val lan: LanConfig? get() {
        val serial = store.settings.getString("lan_serial") ?: return null
        migrateLan()
        return directPrinters.firstOrNull { it.serial == serial }
    }

    /** The name given to the printer with [serial] in Pandy, or null to use the printer's own. */
    fun printerName(serial: String): String? = store.settings.getString("printer_name_$serial")?.trim()?.takeIf { it.isNotEmpty() }

    /** Names the printer in Pandy only (the printer and Home Assistant are left as they are); blank goes back to its own name. */
    fun renamePrinter(serial: String, name: String) {
        val clean = name.trim().capPrinterName().takeIf { it.isNotEmpty() }
        store.settings.putString("printer_name_$serial", clean)
        state.update { s -> s.copy(printers = s.printers?.map { if (it.serial == serial) it.renamed(clean) else it }) }
    }

    /** The name shown for a saved direct printer in the printer picker. */
    fun directName(c: LanConfig) = printerName(c.serial) ?: c.name.ifBlank { c.model }

    private fun savePrinters(printers: List<LanConfig>) {
        store.settings.putString("lan_printers", JsonArray(printers.map { c -> buildJsonObject {
            put("serial", c.serial); put("ip", c.ip); put("model", c.model); put("name", c.name)
        } }).toString())
    }

    private fun saveActive(c: LanConfig) {
        store.secrets.set("lan_code_${c.serial}", c.code)
        savePrinters(directPrinters.filterNot { it.serial == c.serial } + c)
        store.settings.putString("lan_ip", c.ip); store.settings.putString("lan_serial", c.serial)
        store.settings.putString("lan_model", c.model); store.settings.putString("lan_name", c.name)
    }

    private fun migrateLan() {
        if (store.settings.getString("lan_printers") != null) return
        val sn = store.settings.getString("lan_serial") ?: return
        val ip = store.settings.getString("lan_ip") ?: return
        val code = store.secrets.get("lan_code") ?: return
        saveActive(LanConfig(ip, sn, code, store.settings.getString("lan_model") ?: modelName(null, sn), store.settings.getString("lan_name") ?: ""))
        store.secrets.set("lan_code", null)
    }

    fun init(s: PlatformStorage) {
        if (::store.isInitialized) return
        store = s
        migrateLan()
        io.github.gccammelli.pandy.ui.ThemeMode.mode = s.settings.getString("theme") ?: "system"
        token = s.secrets.get("ha_token")
        val url = haUrl
        val t = token
        val haConn = if (url != null && t != null) HaHttp(url, t) else null
        directBackend = lan?.let { DirectPrinter(it, strict = haConn != null) }
        when {
            demo -> { ha = FakeHomeAssistant(); extras = ha }
            mode == "lan" -> {
                ha = when {
                    directBackend != null && haConn != null -> PreferPrimaryBackend(directBackend!!, haConn)
                    directBackend != null -> directBackend
                    else -> haConn
                }
                extras = haConn ?: directBackend ?: ha
            }
            else -> { ha = haConn; extras = haConn }
        }
        if (ha != null) state.value = UiState(on = true)
    }

    /** Direct mode: checks the printer answers with this access code, then saves it. */
    suspend fun connectPrinter(c: LanConfig, createPrinter: (LanConfig) -> DirectPrinter = { DirectPrinter(it, strict = true) }) {
        val d = createPrinter(c)
        try { withContext(Dispatchers.Default) { d.printers() } } catch (e: Exception) { d.stop(); throw e }
        val remote = extras as? HaHttp
        stop()
        directBackend?.stop()
        directBackend = d
        store.settings.putString("mode", "lan")
        saveActive(c)
        ha = remote?.let { PreferPrimaryBackend(d, it) } ?: d
        if (extras == null || extras is DirectPrinter) extras = d
        state.value = UiState(on = true)
        start()
    }

    /**
     * Adds Home Assistant. [asPrinter]: use it for the printer too (Home Assistant mode: works away from home); otherwise
     * it only adds history, files and slicing to direct mode.
     */
    suspend fun connect(url: String, token: String, asPrinter: Boolean = true) {
        val t = token.filterNot { it.isWhitespace() }
        val b = HaHttp(url, t)
        val found = withContext(Dispatchers.Default) { b.printers() }
        if (found.isEmpty()) throw ApiException("Connected, but Home Assistant has no Bambu Lab printers. Add the Bambu Lab integration there first.")
        store.settings.putString("ha_url", b.base)
        store.secrets.set("ha_token", t)
        this.token = t
        extras = b
        if (asPrinter) {
            stop(); directBackend?.stop(); directBackend = null
            store.settings.putString("mode", "ha")
            ha = b
            state.value = UiState(on = true)
            start()
        } else if (directBackend != null) {
            stop()
            ha = PreferPrimaryBackend(directBackend!!, b)
            state.value = UiState(on = true)
            start()
        }
    }

    /**
     * Pandy Slicer, for printing MakerWorld models (see Slicer.kt): at the address the user set, else its add-on through
     * Home Assistant; null without either.
     */
    val slicer: SlicerClient? get() = store.settings.getString("slicer_url")?.let { SlicerClient(it, store.secrets.get("slicer_token")) }
        ?: haApi?.let { SlicerClient(null, null, it) }
    /** The real Home Assistant connection, whether it's the printer's source or only the extras. */
    val haApi get() = (extras ?: ha) as? HaHttp
    val slicerUrl get() = store.settings.getString("slicer_url")
    /** The slicer plugin on the phone is used unless it was turned off (see [usesPhoneSlicer]). */
    val phoneSlicerPreferred get() = store.settings.getString("slicer_backend") != "server"
    fun preferPhoneSlicer(phone: Boolean) = store.settings.putString("slicer_backend", if (phone) null else "server")

    fun setSlicer(url: String?, token: String?) {
        store.settings.putString("slicer_url", url?.trim()?.ifEmpty { null })
        store.secrets.set("slicer_token", token?.trim()?.ifEmpty { null })
    }

    /** The printer's LAN details without switching modes: Home Assistant mode needs them to print MakerWorld models. */
    fun saveLan(c: LanConfig) { saveActive(c) }

    fun switchDirectPrinter(serial: String, createPrinter: (LanConfig) -> DirectPrinter = { DirectPrinter(it, strict = haApi != null) }) {
        val c = directPrinters.firstOrNull { it.serial == serial } ?: return
        if (directBackend != null && lan?.serial == serial) return
        val remote = haApi
        stop(); directBackend?.stop()
        val d = createPrinter(c)
        directBackend = d
        saveActive(c)
        selected = serial
        ha = remote?.let { PreferPrimaryBackend(d, it) } ?: d
        extras = remote ?: d
        state.value = UiState(on = true)
        start()
    }

    /** Forgets Home Assistant (direct mode keeps working). */
    fun removeHa() {
        stop()
        directBackend?.stop()
        val d = lan?.let { DirectPrinter(it) }
        directBackend = d
        store.settings.putString("ha_url", null); store.secrets.set("ha_token", null)
        token = null; ha = d; extras = d
        state.value = UiState(on = d != null)
        if (d != null) start()
    }

    /** Removes only the saved direct printer; Home Assistant and slicer settings remain available. */
    fun removeDirectPrinter() {
        val current = lan
        val remaining = directPrinters.filterNot { it.serial == current?.serial }
        stop(); directBackend?.stop(); directBackend = null
        current?.let { store.secrets.set("lan_code_${it.serial}", null); store.settings.putString("printer_name_${it.serial}", null) }
        savePrinters(remaining)
        store.settings.putString("lan_ip", null); store.settings.putString("lan_serial", null)
        store.settings.putString("lan_model", null); store.settings.putString("lan_name", null)
        store.secrets.set("lan_code", null)
        store.settings.putString("mode", "lan")
        extras = extras?.takeUnless { it is DirectPrinter }
        ha = null
        state.value = UiState()
        remaining.firstOrNull()?.let { switchDirectPrinter(it.serial) }
    }

    fun startDemo() {
        store.settings.putString("demo", "true")
        ha = FakeHomeAssistant(); extras = ha
        state.value = UiState(on = true)
        start()
    }

    fun logout() {
        stop()
        directBackend?.stop(); directBackend = null
        directPrinters.forEach { store.secrets.set("lan_code_${it.serial}", null) }
        store.secrets.set("ha_token", null); store.secrets.set("lan_code", null); store.secrets.set("custom_stream_url", null)
        token = null
        store.settings.clear()
        store.settings.putString("theme", io.github.gccammelli.pandy.ui.ThemeMode.mode)
        ha = null; extras = null
        state.value = UiState()
    }

    /** The printer shown on Devices (Handy shows one at a time and switches from the name). */
    var selected: String?
        get() = store.settings.getString("printer")
        set(v) = store.settings.putString("printer", v)

    fun setTheme(mode: String) { io.github.gccammelli.pandy.ui.ThemeMode.mode = mode; store.settings.putString("theme", mode) }

    /** A camera stream the user added (RTSP or HTTP); it can carry a password, so it lives with the secrets, not the settings backed up with the app. */
    val customStream get() = store.secrets.get("custom_stream_url")?.takeIf { it.isNotBlank() }
    fun setCustomStream(url: String?) = store.secrets.set("custom_stream_url", url?.ifBlank { null })

    fun setting(key: String) = store.settings.getString(key)
    fun setSetting(key: String, value: String?) = store.settings.putString(key, value)

    val timelapseDefault get() = store.settings.getString("timelapse_default") == "true"
    fun setTimelapseDefault(value: Boolean) = store.settings.putString("timelapse_default", value.toString())
    /** Keep unsupported controls visible by default so users can see what Pandy does not expose. */
    val showUnavailable get() = store.settings.getString("show_unavailable") != "false"
    fun setShowUnavailable(value: Boolean) = store.settings.putString("show_unavailable", value.toString())
    /** Print alerts, and the background connection that makes them possible. On unless the user turned it off. */
    val notify get() = store.settings.getString("notify") != "false"
    fun setNotify(value: Boolean) = store.settings.putString("notify", value.toString())
    /** Pandy should stay connected with the screen off, to send alerts. */
    val watching get() = notifier != null && notify && connected && !demo

    fun filamentPreset(serial: String): Map<String, Int> = store.settings.getString("filament_preset_$serial").orEmpty().split(',').mapNotNull { item ->
        val parts = item.split(':', limit = 2)
        if (parts.size == 2 && '|' in parts[0]) parts[1].toIntOrNull()?.let { parts[0] to it } else null
    }.toMap()

    fun setFilamentPreset(serial: String, mapping: Map<String, Int>) {
        store.settings.putString("filament_preset_$serial", mapping.entries.joinToString(",") { "${it.key}:${it.value}" }.ifBlank { null })
    }

    private fun readSetting(key: String): String? = if (::store.isInitialized) store.settings.getString(key) else null
    private fun writeSetting(key: String, value: String?) { if (::store.isInitialized) store.settings.putString(key, value) }

    val filamentPricePerKg: Double?
        get() = readSetting("filament_price_per_kg")?.toDoubleOrNull()?.takeIf { it > 0.0 }

    fun setFilamentPricePerKg(price: Double?) {
        writeSetting("filament_price_per_kg", price?.takeIf { it > 0.0 }?.toString())
    }

    val filamentCurrency: String
        get() = readSetting("filament_currency")?.takeIf { it.isNotBlank() } ?: "€"

    fun setFilamentCurrency(currency: String?) {
        writeSetting("filament_currency", currency?.trim()?.ifBlank { null })
    }

    /** The price set for this spool alone, without the default. */
    fun spoolPriceOverride(spool: Spool?): Double? =
        spool?.entityId?.takeIf { it.isNotBlank() }?.let { readSetting("spool_price_$it")?.toDoubleOrNull()?.takeIf { p -> p > 0.0 } }
    fun spoolPricePerKg(spool: Spool?): Double? = spoolPriceOverride(spool) ?: filamentPricePerKg

    fun setSpoolPricePerKg(entityId: String, price: Double?) {
        writeSetting("spool_price_$entityId", price?.takeIf { it > 0.0 }?.toString())
    }

    // ---------- Live updates ----------

    /**
     * Keeps a websocket open to Home Assistant and applies every state change of the printers' entities. If it drops
     * (Wi-Fi to mobile data, Home Assistant restarting), it reconnects after 1, 2, 4… up to 30 seconds. The app calls
     * [start] when it comes to the foreground and [stop] when it leaves.
     */
    fun start() {
        if (liveJob?.isActive == true) return
        val b = ha ?: return
        liveJob = scope.launch(Dispatchers.Default) {
            var wait = 1_000L
            while (isActive) {
                try {
                    val infos = b.printers()
                    val states = mutableMapOf<String, Entity>()
                    val ids = infos.flatMap { Printer(it, emptyMap()).entityIds }
                    b.stream(buildJsonObject {
                        put("type", "subscribe_entities")
                        put("entity_ids", JsonArray(ids.map { JsonPrimitive(it) }))
                    }) { ev ->
                        applyEntityEvent(states, ev)
                        val snapshot = states.toMap()
                        val before = state.value.printers
                        // The Pandy name is read inside the update, so a rename racing this event can't be overwritten
                        // by the name read before it (a rename changes the state, so this update retries and rereads it).
                        var now: List<Printer> = emptyList()
                        state.update {
                            now = infos.map { i -> Printer(i.copy(customName = printerName(i.serial)), snapshot) }
                            it.copy(printers = now, live = true, error = null)
                        }
                        alert(before, now)
                        wait = 1_000L
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: AuthException) {
                    AppLog.log("ERROR", "connection", "Authentication failed")
                    state.update { it.copy(live = false, error = e.message) }
                    return@launch // a new token is needed; retrying won't help
                } catch (e: Exception) {
                    AppLog.log("ERROR", "connection", "Connection failed; retrying")
                    state.update { it.copy(live = false, error = e.message ?: e.toString()) }
                }
                state.update { it.copy(live = false) }
                delay(wait)
                wait = (wait * 2).coerceAtMost(30_000L)
            }
        }
    }

    private fun alert(before: List<Printer>?, now: List<Printer>) {
        val n = notifier ?: return
        if (visible || !notify || demo) return
        for (p in now) printEvent(before?.firstOrNull { it.serial == p.serial }, p)?.let { n.showEvent(it) }
    }

    /** Dispatches a printer control action (pause, resume, stop) by serial, e.g. from a push notification action. */
    /** Returns the running action so callers can wait for it, or null when the printer is not known (yet). */
    fun actPrinter(serial: String, action: String, err: (String) -> Unit = {}): Job? {
        val p = state.value.printers?.firstOrNull { it.serial == serial } ?: return null
        return p.button(action, err)
    }

    fun stop() { liveJob?.cancel(); liveJob = null }

    fun restart() { stop(); start() }

    // ---------- Actions ----------

    /** Runs a Home Assistant action; the change comes back through the live stream. Errors go to [onError]. */
    fun act(onError: (String) -> Unit = {}, block: suspend HaBackend.() -> Unit) = scope.launch {
        val b = ha ?: return@launch
        try { withContext(Dispatchers.Default) { b.block() } } catch (e: Exception) { onError(e.message ?: e.toString()) }
    }
}

suspend fun HaBackend.printers(): List<PrinterInfo> {
    val (devs, ents) = ws(listOf("config/device_registry/list", "config/entity_registry/list").map { buildJsonObject { put("type", it) } }).map { it as JsonArray }
    return printersFrom(devs, ents)
}

// ---------- Printer controls ----------

fun Printer.light(on: Boolean, err: (String) -> Unit) = Repo.act(err) {
    call("light", if (on) "turn_on" else "turn_off", buildJsonObject { put("entity_id", info.ids["light.chamber_light"]!!) })
}

fun Printer.setSpeed(option: String, err: (String) -> Unit) = Repo.act(err) {
    call("select", "select_option", buildJsonObject { put("entity_id", info.ids["select.printing_speed"]!!); put("option", option) })
}

/** [which]: "nozzle", "bed" or "chamber", or "left_nozzle", "right_nozzle". */
fun Printer.setTarget(which: String, celsius: Int, err: (String) -> Unit) = Repo.act(err) {
    val key = "number.target_${which}_temperature"
    val fallbackKey = if (which.endsWith("nozzle")) "number.target_nozzle_temperature" else null
    val targetKey = if (info.ids.containsKey(key)) key else fallbackKey ?: key
    val id = info.ids[targetKey] ?: throw ApiException("Home Assistant can't set the $which temperature")
    setNumber(id, setpoint(targetKey, celsius))
}

fun Printer.setFan(entityId: String, percent: Int, err: (String) -> Unit) = Repo.act(err) {
    if (percent <= 0) call("fan", "turn_off", buildJsonObject { put("entity_id", entityId) })
    else call("fan", "set_percentage", buildJsonObject { put("entity_id", entityId); put("percentage", percent) })
}

fun Printer.button(key: String, err: (String) -> Unit) = Repo.act(err) { press(this@button, key) }

/** [axis] "X", "Y", "Z" or "Home"; [mm] signed: negative moves X left, Y forward, Z (the bed on X/P/H) up. */
fun Printer.move(axis: String, mm: Int, err: (String) -> Unit) = Repo.act(err) {
    bambu("move_axis", this@move, buildJsonObject { put("axis", axis); put("distance", mm) })
}

/** [extrude] true pushes filament out, false pulls it back. */
fun Printer.extrude(extrude: Boolean, err: (String) -> Unit) = Repo.act(err) {
    bambu("extrude_retract", this@extrude, buildJsonObject { put("type", if (extrude) "Extrude" else "Retract"); put("force", false) })
}

/** [nozzle] "left" or "right" switches the active toolhead on dual-nozzle printers. */
fun Printer.selectExtruder(nozzle: String, err: (String) -> Unit) = Repo.act(err) {
    val idx = if (nozzle == "left") 1 else 0
    try {
        bambu("select_extruder", this@selectExtruder, buildJsonObject { put("extruder_index", idx) })
    } catch (e: CancellationException) {
        throw e
    } catch (e: ApiException) {
        // A toolhead change moves the carriage: send the raw T0/T1 only when the service is known not to exist, never after a timeout or other failure.
        if (!e.isUnsupportedService()) throw e
        bambu("send_command", this@selectExtruder, buildJsonObject { put("command", if (idx == 1) "T1\n" else "T0\n") })
    }
}

fun Printer.skip(ids: List<Int>, err: (String) -> Unit) = Repo.act(err) {
    bambu("skip_objects", this@skip, buildJsonObject { put("objects", ids.joinToString(",")) })
}

/** Unloading is addressed to the AMS (or the external spool holder) feeding the printer, not the printer itself. */
fun Printer.unload(err: (String) -> Unit) = Repo.act(err) {
    val dev = info.ams.firstOrNull()?.haId ?: info.externalDevice ?: throw ApiException("No AMS or spool holder in Home Assistant")
    call("bambu_lab", "unload_filament", buildJsonObject { put("device_id", dev) })
}

fun Printer.load(s: Spool, err: (String) -> Unit) = Repo.act(err) {
    call("bambu_lab", "load_filament", buildJsonObject { put("entity_id", s.entityId) })
}

fun Printer.toggleCamera(on: Boolean, err: (String) -> Unit) = Repo.act(err) {
    call("switch", if (on) "turn_on" else "turn_off", buildJsonObject { put("entity_id", info.ids["switch.camera"] ?: return@act) })
}

/** True when Home Assistant (or the direct backend) says the service itself does not exist, as opposed to the call failing. */
internal fun ApiException.isUnsupportedService(): Boolean {
    val m = toString().lowercase() // "ApiException: <message>": the class name carries none of these phrases
    return "not found" in m || "unknown service" in m || "needs home assistant" in m
}
