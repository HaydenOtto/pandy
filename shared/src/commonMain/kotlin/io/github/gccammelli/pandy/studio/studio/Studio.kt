// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.gcode.GcodeModel
import io.github.gccammelli.pandy.studio.gcode.GcodeParser
import io.github.gccammelli.pandy.studio.io.Stl
import io.github.gccammelli.pandy.studio.io.ThreeMf
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.io.SceneObject
import io.github.gccammelli.pandy.studio.layers.LayerHeights
import io.github.gccammelli.pandy.studio.layers.LayerInput
import io.github.gccammelli.pandy.studio.layers.LayerLimits
import io.github.gccammelli.pandy.studio.layers.LayerPlanner
import io.github.gccammelli.pandy.studio.layers.PlateLayers
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.slicer.Preset
import io.github.gccammelli.pandy.studio.slicer.PresetLibrary
import io.github.gccammelli.pandy.studio.slicer.PrinterModel
import io.github.gccammelli.pandy.studio.slicer.Safety
import io.github.gccammelli.pandy.studio.slicer.Setting
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class SliceState {
    data object Idle : SliceState()
    data class Running(val status: String, val progress: Float?) : SliceState()
    /** [nozzleVolumeTypes]: the nozzle flow types it was sliced for ([SliceJob.nozzleVolumeTypes]; null is Standard). */
    class Done(val run: SliceRun, val gcode: GcodeModel, val warnings: List<String>, val nozzleVolumeTypes: List<String>? = null, val layers: PlateLayers? = null) : SliceState()
    /** [pluginUpdate]: the slicer plugin is too old for this slice; a newer one fixes it. */
    data class Failed(val message: String, val pluginUpdate: Boolean = false) : SliceState()
}

enum class BuildPlate(val slicerName: String, val shortLabel: String, val temperatureKey: String) {
    COOL("Cool Plate", "Cool", "cool_plate_temp"),
    ENGINEERING("Engineering Plate", "Engineering", "eng_plate_temp"),
    HIGH_TEMP("High Temp Plate", "High Temp", "hot_plate_temp"),
    TEXTURED_PEI("Textured PEI Plate", "Textured PEI", "textured_plate_temp"),
}

/** The app's state: presets, the plate, the user's setting changes and the last slice. */
class Studio(private var platform: Platform, private val scope: CoroutineScope) {
    val scene = Scene()
    var library by mutableStateOf<PresetLibrary?>(null); private set
    var schema by mutableStateOf<io.github.gccammelli.pandy.studio.slicer.Schema?>(null); private set
    var printers by mutableStateOf<List<PrinterModel>>(emptyList()); private set
    var printer by mutableStateOf<Preset?>(null); private set
    var plate by mutableStateOf(BuildPlate.TEXTURED_PEI); private set
    var processes by mutableStateOf<List<Preset>>(emptyList()); private set
    var process by mutableStateOf<Preset?>(null); private set
    var filamentChoices by mutableStateOf<List<Preset>>(emptyList()); private set
    /** The plate's filaments (AMS slots), each a system preset and a display colour. */
    val filaments = mutableStateListOf<Pair<Preset, String>>()
    /** The user's process changes over the selected process preset, as Bambu Studio marks them modified. */
    val overrides = mutableStateMapOf<String, Setting>()
    var state by mutableStateOf<SliceState>(SliceState.Idle)
    var loadError by mutableStateOf<String?>(null)
    var engine by mutableStateOf<io.github.gccammelli.pandy.studio.slicer.EngineInfo?>(null); private set
    var engines by mutableStateOf<List<io.github.gccammelli.pandy.studio.slicer.EngineChoice>>(emptyList()); private set
    var loading by mutableStateOf(false); private set
    private var sliceJob: Job? = null
    /** The connected printer (its serial), its preset and the flow type of each of its nozzles (left first), as it reports them. */
    private data class Connected(val printer: String?, val preset: String, val types: List<String>?)
    private var connected by mutableStateOf<Connected?>(null)
    /** The host the tab started with keeps the engine choice, whichever engine's settings are in use. */
    private val root = platform
    private var restored = false

    /** Keep the model geometry, discard settings and preview from the previous engine. */
    fun chooseEngine(id: String, reload: Boolean = false): Job? {
        require(!loading && state !is SliceState.Running) { "Wait for the current operation to finish." }
        require(engines.any { it.id == id }) { "This engine is not installed." }
        if (engine?.id == id && !reload) return null
        val next = platform.forEngine(id)
        val preferred = printer?.name
        invalidate()
        platform = next
        library = null; schema = null; engine = null; printer = null; process = null
        scene.bed = Bed() // the previous printer's bed must not stay if the new engine fails to load
        printers = emptyList(); processes = emptyList(); filamentChoices = emptyList()
        overrides.clear(); filaments.clear(); syncColors()
        scene.allObjects.forEach { it.filament = 0 }
        return load(preferred, preferRequested = true)
    }

    /** [preferredPrinter]: the preset to start with when the user hasn't chosen one (the connected printer's). */
    fun load(preferredPrinter: String? = null, preferRequested: Boolean = false) = scope.launch {
        loadError = null
        loading = true
        runCatching {
            sliceJob?.join()
            var info = platform.engineInfo()
            engines = platform.engines()
            var remembered = false
            if (!restored) {
                restored = true
                val saved = root.loadSetting("engine")
                if (saved != null && saved != info.id && engines.any { it.id == saved }) {
                    platform = platform.forEngine(saved)
                    remembered = true
                }
            }
            // A remembered engine that no longer loads must not lock the tab: open with the plugin's own
            // default instead. The choice stays saved, so the engine is back once it works again.
            val (lib, loadedPrinters, loadedSchema) = try {
                if (remembered) info = platform.engineInfo()
                open()
            } catch (e: Exception) {
                if (!remembered || e is kotlinx.coroutines.CancellationException) throw e
                platform = root
                info = platform.engineInfo()
                open()
            }
            schema = loadedSchema
            library = lib
            printers = loadedPrinters
            plate = BuildPlate.values().firstOrNull { it.slicerName == platform.loadSetting("plate") } ?: BuildPlate.TEXTURED_PEI
            val saved = platform.loadSetting("printer")
            val requested = printers.flatMap { it.nozzles }.firstOrNull { it.name == preferredPrinter }
            val p = (if (preferRequested) requested else null)
                ?: printers.flatMap { it.nozzles }.firstOrNull { it.name == saved }
                ?: printers.flatMap { it.nozzles }.firstOrNull { it.name == preferredPrinter }
                ?: printers.flatMap { it.nozzles }.firstOrNull { it.name == "Bambu Lab X1 Carbon 0.4 nozzle" }
                ?: printers.firstOrNull()?.nozzles?.firstOrNull()
                ?: error("No printer profiles were found.")
            choosePrinter(p)
            engine = info
            if (!remembered || platform !== root) root.saveSetting("engine", info.id)
        }.onFailure { loadError = it.message ?: it.toString() }
        loading = false
    }

    private suspend fun open(): Triple<PresetLibrary, List<PrinterModel>, io.github.gccammelli.pandy.studio.slicer.Schema> {
        val source = platform.profiles()
        val (lib, loadedPrinters) = withContext(Dispatchers.Default) {
            val l = PresetLibrary(source)
            val p = l.printers()
            require(p.isNotEmpty()) { "No printer profiles were found." }
            l to p
        }
        return Triple(lib, loadedPrinters, withContext(Dispatchers.Default) { io.github.gccammelli.pandy.studio.slicer.Schema.load(source) })
    }

    fun choosePrinter(p: Preset) {
        val lib = library ?: return
        printer = p
        platform.saveSetting("printer", p.name)
        scene.bed = io.github.gccammelli.pandy.studio.studio.Bed.of((p["printable_area"] as? Setting.Many)?.values, p.string("printable_height"),
            (p["bed_exclude_area"] as? Setting.Many)?.values)
        loadPlate(p)
        processes = lib.processes(p.name)
        process = processes.firstOrNull { it.name == p.string("default_print_profile") } ?: processes.firstOrNull { it.name.startsWith("0.20mm Standard") } ?: processes.firstOrNull()
        filamentChoices = lib.filaments(p.name).sortedWith(compareBy({ !it.name.startsWith("Bambu") }, { it.name }))
        val default = (p["default_filament_profile"] as? Setting.Many)?.values?.firstOrNull() ?: p.string("default_filament_profile")
        val keep = filaments.map { (f, c) -> (filamentChoices.firstOrNull { it.name.substringBefore(" @") == f.name.substringBefore(" @") } ?: f) to c }
        filaments.clear()
        if (keep.isNotEmpty() && keep.all { (f, _) -> f in filamentChoices }) filaments.addAll(keep)
        else (filamentChoices.firstOrNull { it.name == default } ?: filamentChoices.firstOrNull())?.let { filaments.add(it to colorOf(it)) }
        syncColors(); invalidate()
    }

    private var plateJob: Job? = null

    /** Draws the printer's own plate when the plugin carries its model; the plain rectangle stays otherwise. */
    private fun loadPlate(p: Preset) {
        plateJob?.cancel()
        val host = platform
        plateJob = scope.launch {
            val mesh = runCatching {
                val model = p.string("printer_model") ?: return@runCatching null
                val file = host.profiles().read("profiles/BBL/machine/$model.json")
                    ?.let { kotlinx.serialization.json.Json.parseToJsonElement(it) as? kotlinx.serialization.json.JsonObject }
                    ?.get("bed_model")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content } ?: return@runCatching null
                host.plateModel(file)?.let { withContext(Dispatchers.Default) { io.github.gccammelli.pandy.studio.io.Stl.read(it) } }
            }.getOrNull()
            if (printer == p && mesh != null) scene.bed = scene.bed.copy(plate = mesh)
        }
    }

    /**
     * The printer Pandy is connected to ([printer]: its serial): its preset ([io.github.gccammelli.pandy.printerPreset], null
     * while its nozzle size is unreported) and the flow type of each nozzle ([io.github.gccammelli.pandy.nozzleFlows], null
     * for one that hasn't said). A plate for that preset is sliced for those nozzles.
     */
    fun setConnectedNozzles(preset: String?, types: List<String?>?, printer: String? = null) {
        // A printer that stops reporting (offline, reconnecting) keeps what it said last: the slice isn't thrown away for
        // it, and a nozzle that did report still counts. Another printer of the same model doesn't inherit them.
        val last = connected?.takeIf { printer != null && it.printer == printer }
        val p = preset ?: last?.preset // its nozzle size unreported: the last preset stays
        val kept = last?.takeIf { it.preset == p }?.types // what it said last for that preset
        val next = if (types == null) kept
            else types.mapIndexed { i, t -> t ?: kept?.takeIf { it.size == types.size }?.get(i) }.takeIf { null !in it }?.filterNotNull()
        val before = nozzleVolumeTypes()
        connected = p?.let { Connected(printer, it, next) }
        if (nozzleVolumeTypes() != before) invalidate()
    }

    /**
     * The nozzle flow types the plate is sliced for: the connected printer's, when it is the chosen printer and has a
     * nozzle that isn't Standard. Null slices for Standard nozzles, as before the slicer knew about them.
     */
    fun nozzleVolumeTypes(): List<String>? = flowFor()?.second

    /** The chosen printer and the flow types its plate is sliced for ([nozzleVolumeTypes]), or null. */
    private fun flowFor(): Pair<Preset, List<String>>? {
        val c = connected ?: return null
        val p = printer?.takeIf { it.name == c.preset } ?: return null
        val types = c.types?.takeIf { t -> t.any { it != io.github.gccammelli.pandy.STANDARD_FLOW } } ?: return null
        return (p to types).takeIf { types.size == list(p, "nozzle_diameter").size.coerceAtLeast(1) }
    }

    /** Why the chosen printer's profile can't slice for the connected printer's nozzles, or null. */
    fun nozzleProblem(): String? {
        val (p, types) = flowFor() ?: return null
        val kinds = list(p, "extruder_type")
        // A profile without the list (none of Bambu's 02.08 ones) leaves the choice to the slicer.
        val variants = list(p, "extruder_variant_list").ifEmpty { return null }
        val i = types.indices.firstOrNull { i ->
            types[i] != io.github.gccammelli.pandy.STANDARD_FLOW &&
                "${kinds.getOrElse(i) { "Direct Drive" }} ${types[i]}" !in variants.getOrElse(i) { "" }.split(',').map(String::trim)
        } ?: return null
        val side = when { types.size == 1 -> ""; i == 0 -> " left"; else -> " right" }
        val article = if (types[i].first() in "AEIOU") "an" else "a"
        return "${p.name.removePrefix("Bambu Lab ")} has no slicer settings for $article ${types[i]} nozzle (the$side nozzle the printer reports). " +
            "Fit a nozzle the profile supports."
    }

    private fun list(p: Preset, key: String): List<String> = when (val v = p[key]) {
        is Setting.Many -> v.values
        null -> emptyList()
        else -> listOf(v.first)
    }

    fun chooseProcess(p: Preset) { process = p; invalidate() }

    fun choosePlate(p: BuildPlate) { plate = p; platform.saveSetting("plate", p.slicerName); invalidate() }

    fun incompatibleFilaments(plate: BuildPlate): List<Preset> = filaments.map { it.first }.distinctBy { it.name }
        .filter { it.string(plate.temperatureKey) == "0" }

    fun setFilament(slot: Int, preset: Preset, color: String = colorOf(preset)) {
        if (slot < filaments.size) filaments[slot] = preset to color else filaments.add(preset to color)
        syncColors(); invalidate()
    }

    fun setColor(slot: Int, color: String) { filaments.getOrNull(slot)?.let { filaments[slot] = it.first to color }; syncColors() }

    fun removeFilament(slot: Int) {
        if (filaments.size <= 1) return
        filaments.removeAt(slot)
        scene.allObjects.forEach { if (it.filament >= filaments.size) it.filament = 0 }
        syncColors(); invalidate()
    }

    private fun syncColors() { scene.colors = filaments.map { it.second }; scene.touch() }
    private fun colorOf(p: Preset) = p.string("default_filament_colour")?.takeIf { it.startsWith("#") } ?: "#E0409C"

    /** The value the slice will use for a process option: the user's change, else the preset's. */
    fun value(key: String): Setting? = overrides[key] ?: process?.get(key)

    fun set(key: String, value: Setting) {
        if (key in io.github.gccammelli.pandy.studio.slicer.BLOCKED_OPTIONS) return
        if (process?.get(key) == value) overrides.remove(key) else overrides[key] = value
        invalidate()
    }

    fun reset(key: String) { overrides.remove(key); invalidate() }

    /** Any change to the plate or settings makes the last slice stale. */
    fun invalidate() {
        sliceJob?.cancel()
        if (state !is SliceState.Idle) state = SliceState.Idle
        if (scene.mode == ViewMode.PREVIEW) scene.mode = ViewMode.PREPARE
        scene.preview = null
    }

    /** Puts a sample model on the plate being edited, or, with [replace], in place of everything in the editor. */
    fun addSample(name: String, mesh: io.github.gccammelli.pandy.studio.model.Mesh, replace: Boolean = false) {
        if (replace) scene.replacePlates(listOf(ScenePlate()))
        val po = PlateObject.of(scene.newId(), SceneObject(name, mesh, Mat4.identity()))
        po.x = scene.bed.centerX; po.y = scene.bed.centerY
        scene.add(po)
        if (scene.objects.size > 1) arrangePlate()
        invalidate()
    }

    fun duplicate(id: Long) {
        val o = scene.objects.firstOrNull { it.id == id } ?: return
        scene.add(o.copy(scene.newId())); arrangePlate(); invalidate()
    }

    /**
     * Puts a file's models on the plate being edited. A 3MF project (its own plates and print settings, as MakerWorld's)
     * adds its plates after the others, geometry and placement only: Studio slices them with its own settings; its
     * plate [plate] (plater id) becomes the one being edited. With [replace] the file takes the place of everything in
     * the editor instead. A file that can't be read throws before anything changes.
     */
    fun addFile(name: String, bytes: ByteArray, plate: Int = 1, replace: Boolean = false) {
        if (isProject(name, bytes)) {
            val project = projectPlates(bytes)
            val plates = projectScenePlates(bytes, project)
            val edit = project.orEmpty().indexOfFirst { it.id == plate }.coerceAtLeast(0)
            if (replace) { scene.replacePlates(plates, edit); invalidate(); return }
            // The project's first plate fills the plate being edited when that one is empty and last, so the plates stay in order.
            val first = if (scene.objects.isEmpty() && scene.current == scene.plates.lastIndex) scene.current else scene.addPlate()
            scene.plates[first].name = plates[0].name; scene.plates[first].objects.addAll(plates[0].objects)
            plates.drop(1).forEach { scene.plates.add(it) }
            scene.selectPlate(first + edit); scene.touch(); invalidate()
            return
        }
        val objects = if (name.lowercase().endsWith(".3mf")) ThreeMf.read(bytes).also { require(it.isNotEmpty()) { "This file has no objects." } }
        else listOf(SceneObject(name.substringBeforeLast('.'), Stl.read(bytes), Mat4.identity()))
        if (replace) scene.replacePlates(listOf(ScenePlate()))
        objects.forEach { o ->
            PlateObject.of(scene.newId(), o).also { po ->
                // Drop new models in the middle of the bed when they come from a file with no placement of their own.
                if (!name.lowercase().endsWith(".3mf") || objects.size == 1) { po.x = scene.bed.centerX; po.y = scene.bed.centerY }
                scene.add(po)
            }
        }
        if (scene.objects.size > 1 && !name.lowercase().endsWith(".3mf")) arrangePlate()
        invalidate()
    }

    /** Opens a 3MF project in place of what is in the editor: all its plates, editing its plate [plate] (plater id). */
    fun openProject(bytes: ByteArray, plate: Int = 1) {
        val project = projectPlates(bytes)
        scene.replacePlates(projectScenePlates(bytes, project), project.orEmpty().indexOfFirst { it.id == plate }.coerceAtLeast(0))
        invalidate()
    }

    /** Edits plate [index] (0-based): a slice is of one plate, so the last one no longer shows. */
    fun selectPlate(index: Int) { if (index != scene.current) { scene.selectPlate(index); invalidate() } }

    fun addPlate() { scene.selectPlate(scene.addPlate()); invalidate() }

    fun removePlate(index: Int) { scene.removePlate(index); invalidate() }

    /** Moves an object to plate [target], or to a new plate when [target] is past the last one. */
    fun moveToPlate(id: Long, target: Int) {
        require(target >= 0) { "There is no plate ${target + 1}." }
        if (scene.objects.none { it.id == id }) return
        scene.moveToPlate(id, if (target in scene.plates.indices) target else scene.addPlate())
        invalidate()
    }

    /**
     * A project's plates as Studio edits them. Each keeps its own layout, centred on this bed: in the build, Bambu Studio
     * puts plates side by side, so their positions are far off the first plate.
     */
    private fun projectScenePlates(bytes: ByteArray, project: List<ProjectPlate>?): List<ScenePlate> {
        val items = ThreeMf.readBuild(bytes)
        val plates = project?.takeIf { it.isNotEmpty() } ?: listOf(ProjectPlate(1, "", items.map { it.first }.toSet()))
        require(plates.any { p -> items.any { it.first in p.instances } }) { "This project has no objects." }
        return plates.map { p ->
            ScenePlate(p.name).also { sp ->
                val added = items.filter { it.first in p.instances }.map { PlateObject.of(scene.newId(), it.second) }
                added.map { it.worldBounds() }.reduceOrNull { a, b -> a.union(b) }?.let { all ->
                    val dx = scene.bed.centerX - all.center.x; val dy = scene.bed.centerY - all.center.y
                    added.forEach { it.x += dx; it.y += dy }
                }
                sp.objects.addAll(added)
            }
        }
    }

    /** [layers]: the plate's layer plan, whose height profiles go into the 3MF (layerPlan() when not given). */
    fun job(layers: PlateLayers? = layerPlan()): SliceJob? {
        val p = printer ?: return null; val pr = process ?: return null
        if (filaments.isEmpty() || scene.objects.isEmpty()) return null
        // By object, the X1's first-layer scan would run between objects, moving the head where nothing checks it. It
        // goes in as a process setting (the engine takes it there; the printer's own profile must stay as it is),
        // where the engine has it at all: if not, the sliced file's check refuses a scan between objects anyway.
        val noScan = if (byObject && schema?.get("scan_first_layer") != null && "scan_first_layer" !in overrides) mapOf("scan_first_layer" to Setting.One("0")) else emptyMap()
        return SliceJob(ThreeMf.writePlain(scene.sceneObjects(), plate.slicerName, layers?.objects?.map { it.profile }.orEmpty()), p.name, pr.name,
            filaments.map { it.first.name }, overrides.toMap() + noScan,
            nozzleVolumeTypes = nozzleVolumeTypes(),
            printerIncludes = library?.includes(p.name).orEmpty())
    }

    /** A setting as the slice will see it: the process's (with the user's changes), else the printer's. */
    private fun option(key: String): String? = value(key)?.first ?: printer?.string(key)

    /**
     * The layer heights this printer and process allow: the first layer and layer height from the process, the
     * limits of every nozzle from the printer. Null until presets are loaded or when they give no layer height.
     */
    fun layerLimits(): LayerLimits? {
        val p = printer ?: return null
        fun numbers(s: Setting?) = when (s) { is Setting.Many -> s.values; is Setting.One -> listOf(s.value); null -> emptyList() }
            .mapNotNull { it.trim().toDoubleOrNull() }
        val layer = option("layer_height")?.toDoubleOrNull()?.takeIf { it > 0 } ?: return null
        // Over a raft, both engines start the object with a normal layer (Slicing.cpp: first_object_layer_height =
        // layer_height), and OrcaSlicer replaces a profile that starts otherwise.
        val raft = (option("raft_layers")?.toIntOrNull() ?: 0) > 0
        val first = if (raft) layer else option("initial_layer_print_height")?.toDoubleOrNull()?.takeIf { it > 0 } ?: layer
        return LayerLimits.of(numbers(p["nozzle_diameter"]), numbers(p["min_layer_height"]), numbers(p["max_layer_height"]), layer, first)
    }

    /**
     * Whether the slice will have a prime tower: it is on, not a vase, and the plate's objects use several filaments, or
     * a smooth timelapse (or the H2D's wrapping detection) needs one. The engine leaves the tower out when every object
     * uses one filament, however many the job lists (checked against Bambu Studio's command line). A missing setting
     * counts as on, the stricter case for layer heights; the engine still refuses layers a tower can't take.
     */
    fun primeTower(): Boolean = (option("enable_prime_tower") ?: "1") == "1" && option("spiral_mode") != "1" &&
        (toolsUsed().size > 1 || option("timelapse_type") == "1" || option("enable_wrapping_detection") == "1")

    /** 1-based filaments the plate prints with: each object's, and the supports' when they name their own (0 = the object's). */
    private fun toolsUsed(): Set<Int> {
        val used = scene.objects.map { it.filament + 1 }.toMutableSet()
        if (option("enable_support") == "1" || (option("raft_layers")?.toIntOrNull() ?: 0) > 0)
            for (key in listOf("support_filament", "support_interface_filament")) option(key)?.toIntOrNull()?.takeIf { it in 1..filaments.size }?.let { used += it } // a filament the job lacks: the engine uses the object's
        return used
    }

    /** Each object's mesh as placed, from Z 0 at its bottom, and its height. */
    private fun placed(o: PlateObject): Pair<io.github.gccammelli.pandy.studio.model.Mesh, Double> {
        val world = o.mesh.transformed(o.transform())
        val b = world.bounds()
        if (b.isEmpty) return world to 0.0
        val p = world.positions
        for (i in 2 until p.size step 3) p[i] -= b.min.z
        return world to (b.max.z - b.min.z).toDouble()
    }

    /**
     * The layer plan of the plate being edited: each object's layers and engine height profile, and what stops the
     * slice. Null until presets are loaded. Objects share one stack when the plate has a prime tower.
     */
    fun layerPlan(objects: List<PlateObject> = scene.objects): PlateLayers? {
        val limits = layerLimits() ?: return if (printer != null && process != null && objects.any { !it.layers.isUniform })
            PlateLayers(emptyList(), listOf("Variable layer heights need the process's layer height, which these presets don't give."), emptyList(), false)
        else null
        val errors = ArrayList<String>()
        val inputs = objects.map { o ->
            val (mesh, height) = placed(o)
            errors += LayerPlanner.problems(o.name, o.layers, height, limits)
            val target = if (o.layers.adaptive != null) LayerPlanner.target(o.layers, height, limits, mesh.positions, mesh.indices)
                else LayerPlanner.target(o.layers, height, limits)
            LayerInput(o.name, height, target, !o.layers.isUniform, o.layers.ranges)
        }
        val plan = LayerPlanner.plate(inputs, limits, primeTower())
        if (plan.custom) {
            // OrcaSlicer's default tree style is organic (Print.cpp: "Orca: use organic as default"); a raft is support too.
            val organic = option("support_style") == "tree_organic" || engine?.id == "orca" && (option("support_style") ?: "default") == "default"
            if ((option("enable_support") == "1" || (option("raft_layers")?.toIntOrNull() ?: 0) > 0) && option("support_type")?.startsWith("tree") == true && organic)
                errors += "Variable layer heights don't work with organic tree supports: choose another support style, or uniform layers."
            if (engine?.id == "orca" && filaments.any { (f, _) -> f.string("filament_shrinkage_compensation_z")?.removeSuffix("%")?.toDoubleOrNull()?.let { it != 100.0 } == true })
                errors += "Variable layer heights don't work with a filament's Z shrinkage compensation: set it to 100% or use uniform layers."
            if (plan.shared && option("independent_support_layer_height") == "1" && option("enable_support") == "1")
                errors += "The prime tower needs supports on the objects' layers: turn off independent support layer height."
            if (plan.shared && option("precise_z_height") == "1" && plan.objects.any { kotlin.math.abs(it.plan.top - it.height) > 1e-4 })
                errors += "Precise Z height would change the shared layers the prime tower needs: turn it off, or give the objects heights the layers can end on."
        }
        return if (errors.isEmpty()) plan else PlateLayers(plan.objects, errors + plan.errors, plan.notes, plan.shared)
    }

    /** Sets an object's layer heights. */
    fun setLayers(id: Long, layers: LayerHeights) {
        val o = scene.allObjects.firstOrNull { it.id == id } ?: return
        if (o.layers == layers) return
        o.layers = layers; scene.touch(); invalidate()
    }

    /** Gives every object on the plate being edited the layer settings of object [id]. */
    fun shareLayers(id: Long) {
        val from = scene.objects.firstOrNull { it.id == id } ?: return
        scene.objects.forEach { it.layers = from.layers }
        scene.touch(); invalidate()
    }

    /** The plate's filaments as a print needs them: slot (from 1), type and colour of each one an object uses. */
    fun usedFilaments(): List<Map<String, String>> =
        scene.objects.map { it.filament }.distinct().sorted().ifEmpty { listOf(0) }.mapNotNull { i ->
            filaments.getOrNull(i)?.let { (preset, color) ->
                mapOf("id" to "${i + 1}", "type" to (preset.string("filament_type") ?: preset.name.substringBefore(" @")), "color" to color)
            }
        }

    /** Whether the plate prints one object after another (the process's print sequence, or the user's change to it). */
    val byObject get() = value("print_sequence")?.first == "by object"

    private var sequenceMemo: Pair<Any, List<String>>? = null

    /**
     * Why the plate can't be printed one object after another (empty when it prints by layer): the toolhead's room
     * round each object, from the printer preset, and each object's height for its place in the print order.
     */
    fun sequenceProblems(fresh: Boolean = false): List<String> {
        if (!byObject) return emptyList()
        val p = printer ?: return emptyList()
        val key = listOf(scene.version, scene.current, p.name, process?.name, overrides.toMap())
        if (!fresh) sequenceMemo?.let { (k, v) -> if (k == key) return v }
        val objects = scene.objects.toList()
        val names = objects.map { it.name }.let { n -> n.mapIndexed { i, name -> if (n.count { it == name } > 1) "$name (${n.subList(0, i + 1).count { it == name }})" else name } }
        val footprints = objects.mapIndexed { i, o -> o.footprint().let { (hull, h) -> io.github.gccammelli.pandy.studio.slicer.Footprint(names[i], hull, h) } }
        fun setting(k: String) = value(k)?.first ?: p.string(k) ?: io.github.gccammelli.pandy.studio.slicer.SequentialPlate.ENGINE_DEFAULTS[k]
        val c = io.github.gccammelli.pandy.studio.slicer.Clearance.of(p.string("printer_model")) { p.string(it) }
        val skirt = io.github.gccammelli.pandy.studio.slicer.SequentialPlate.skirtReach(::setting)
        val brim = io.github.gccammelli.pandy.studio.slicer.SequentialPlate.brimReach(::setting)
        val out = io.github.gccammelli.pandy.studio.slicer.SequentialPlate.check(footprints, c, skirt, brim).map { it.message(names) }
        sequenceMemo = key to out
        return out
    }

    /** Arranges the plate; printing by object, far enough apart for the toolhead and in a safe print order. */
    fun arrange() { arrangePlate(); invalidate() }

    private fun arrangePlate() {
        val p = printer
        if (byObject && p != null) {
            fun setting(k: String) = value(k)?.first ?: p.string(k) ?: io.github.gccammelli.pandy.studio.slicer.SequentialPlate.ENGINE_DEFAULTS[k]
            val c = io.github.gccammelli.pandy.studio.slicer.Clearance.of(p.string("printer_model")) { p.string(it) }
            val reach = c.radius + io.github.gccammelli.pandy.studio.slicer.SequentialPlate.skirtReach(::setting) +
                io.github.gccammelli.pandy.studio.slicer.SequentialPlate.brimReach(::setting) + 1.0
            scene.orderByHeight()
            // In print order, lowest first, rows the reach apart (wider than the rod's): an object taller than the rod
            // ends its row, so nothing printed after it is level with it under the rod.
            val rod = c.heightToRod
            val last = scene.objects.lastOrNull()
            scene.arrange(reach.toFloat(), inOrder = true) { it !== last && it.worldBounds().size.z > rod }
        } else scene.arrange()
    }

    /** Whether there is something to slice (cheap: does not build the job). */
    val canSlice get() = printer != null && process != null && filaments.isNotEmpty() && scene.objects.isNotEmpty()

    fun slice() {
        nozzleProblem()?.let { sliceJob?.cancel(); state = SliceState.Failed(it); return }
        sequenceProblems(fresh = true).firstOrNull()?.let { sliceJob?.cancel(); state = SliceState.Failed("Can't print one object after another: $it"); return }
        val layers = layerPlan()
        if (layers != null && layers.errors.isNotEmpty()) { sliceJob?.cancel(); state = SliceState.Failed(layers.errors.distinct().joinToString("\n")); return }
        val job = job(layers) ?: return
        val raft = (option("raft_layers")?.toIntOrNull() ?: 0) > 0
        sliceJob?.cancel()
        state = SliceState.Running("Preparing", null)
        sliceJob = scope.launch {
            val refusal = arrayOfNulls<String>(2) // [reason, previous line]
            val run = try {
                platform.slice(job) { line ->
                    (validateError(line) ?: refusal[1]?.takeIf { "run found error" in line }?.let(::plainReason))?.let { refusal[0] = it }
                    refusal[1] = line
                    progressOf(line)?.let { (status, p) -> state = SliceState.Running(status, p) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // A plugin up to 0.1.4 doesn't know the nozzle flow types: it refuses the job rather than slice for Standard nozzles.
                val requested = job.nozzleVolumeTypes
                val message = refusal[0] ?: e.message ?: e.toString()
                state = if (requested != null && "Unsupported editor job field" in message) SliceState.Failed(oldPluginNozzles(requested), pluginUpdate = true)
                    else SliceState.Failed(message)
                return@launch
            }
            ensureActive()
            if (!run.ok) {
                state = SliceState.Failed(failureReason(run))
                return@launch
            }
            state = SliceState.Running("Loading preview", 1f)
            val (model, warnings, sliced) = withContext(Dispatchers.Default) {
                val files = Zip.read(run.sliced!!)
                val text = files["Metadata/plate_1.gcode"]?.decodeToString() ?: ""
                val parsed = GcodeParser.parse(text)
                Triple(parsed, Safety.problems(text) + (layers?.let { LayerPlanner.verify(parsed.layers.map { it.z.toDouble() }, it, raft) }.orEmpty()),
                    io.github.gccammelli.pandy.studio.slicer.slicedNozzleVolumeTypes(files))
            }
            // What the file tells the printer, not what was asked: a plugin that dropped the types would slice for Standard.
            val flow = sliced?.takeIf { t -> t.any { it != io.github.gccammelli.pandy.STANDARD_FLOW } }
            if (flow != job.nozzleVolumeTypes) { state = SliceState.Failed(slicedForOtherNozzles(job.nozzleVolumeTypes), pluginUpdate = true); return@launch }
            scene.preview = model
            scene.layerLow = 1; scene.layerHigh = model.layers.size
            scene.mode = ViewMode.PREVIEW
            state = SliceState.Done(run, model, warnings, flow, layers)
        }
    }

    fun cancel() { sliceJob?.cancel(); state = SliceState.Idle }

    companion object {
        fun slicedForOtherNozzles(types: List<String>?) = "The slicer didn't slice this plate for your printer's " +
            "${io.github.gccammelli.pandy.nozzleFlowName(types)} nozzles. Update the Pandy slicer plugin and slice again."

        /** What a plugin that predates nozzle flow types means when it refuses a job for [types]. */
        fun oldPluginNozzles(types: List<String>) = "Your printer has ${io.github.gccammelli.pandy.nozzleFlowName(types)} " +
            "nozzles, and this version of the Pandy slicer plugin only slices for Standard ones. Update the Pandy slicer plugin and slice again."

        /** Whether a file is a 3MF project (plates, print settings) rather than a plain model. Unpacks the file. */
        fun isProject(name: String, bytes: ByteArray) = name.lowercase().endsWith(".3mf") && runCatching { requirePlainEditorModel(bytes) }.isFailure

        /** Bambu Studio's CLI logs its steps; these map to the progress shown while slicing. */
        private val STEPS = listOf(
            "load_" to ("Reading the plate" to .05f), "Initializing StaticPrintConfigs" to ("Starting" to .02f),
            "slicing" to ("Slicing layers" to .25f), "perimeters" to ("Generating walls" to .4f), "infill" to ("Generating infill" to .55f),
            "support" to ("Generating supports" to .65f), "export_gcode" to ("Writing G-code" to .8f), "gcode" to ("Writing G-code" to .8f),
            "export_3mf" to ("Packing the file" to .95f),
        )

        /**
         * Why a slice failed. Bambu Studio's command line reports a refused plate as "There are some incorrect slicing
         * parameters in the 3mf"; its log has the real reason ("got error when validate: …", e.g. a prime tower over
         * mismatched layers, or objects too close for printing one by one), which is what the user needs.
         */
        fun failureReason(run: SliceRun): String {
            val stop = run.log.indexOfLast { "run found error" in it }
            return run.log.asReversed().firstNotNullOfOrNull(::validateError)
                ?: run.log.getOrNull(stop - 1)?.takeIf { stop > 0 }?.let(::plainReason) ?: run.outcome?.message?.takeIf { it.isNotBlank() && it != "Success." }
                ?: ("The slicer stopped (code ${run.exitCode})." + run.log.takeLast(3).joinToString("\n", "\n"))
        }

        /**
         * OrcaSlicer prints the reason on its own line, just before "run found error": that line, when it reads as a
         * sentence rather than a log record.
         */
        fun plainReason(line: String): String? = line.trim().takeIf { it.length in 8..400 && it[0].isUpperCase() && !it.startsWith("[") }

        /** The reason in a log line "… got error when validate: The prime tower …", or null. */
        fun validateError(line: String): String? = line.substringAfter("got error when validate:", "").trim().takeIf { it.isNotEmpty() }

        fun progressOf(line: String): Pair<String, Float>? = STEPS.firstOrNull { line.contains(it.first, ignoreCase = true) }?.second
    }
}
