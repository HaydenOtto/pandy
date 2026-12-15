// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Nozzle flow types through the real slicers (issue #142: a plate sliced for Standard nozzles is refused by an X2D with
 * High Flow ones). Bambu Studio's and OrcaSlicer's command lines, the releases the plugin builds from source, run here:
 *
 *     PANDY_BAMBU_CLI=~/bs-test/bambu-studio/AppRun PANDY_BAMBU_RESOURCES=~/bs-test/bambu-studio/resources \
 *     PANDY_ORCA_CLI=…/squashfs-root/AppRun PANDY_ORCA_RESOURCES=…/orcaslicer/resources \
 *       ./gradlew :shared:testDebugUnitTest --tests '*EngineNozzleFlowTest*'
 *
 * An engine without its variables is skipped. Each case slices through Studio for a connected printer's nozzles and
 * reads the sliced file back: what it tells the printer (slice_info.config), the settings it records, and that the
 * High Flow variant's values were the ones sliced with.
 */
class BambuEngineNozzleFlowTest : EngineNozzleFlowTest("bambu", "PANDY_BAMBU")
class OrcaEngineNozzleFlowTest : EngineNozzleFlowTest("orca", "PANDY_ORCA")

abstract class EngineNozzleFlowTest(private val engineId: String, env: String) {
    private val cli = System.getenv("${env}_CLI")?.let(::File)
    private val resources = System.getenv("${env}_RESOURCES")?.let(::File)

    private inner class Desktop : Platform {
        val settings = mutableMapOf<String, String>()
        val jobs = mutableListOf<SliceJob>()
        override suspend fun pickModels() = emptyList<Pair<String, ByteArray>>()
        override suspend fun engineInfo() = EngineInfo("desktop", "desktop", "desktop", id = engineId, name = engineId)
        override fun loadSetting(key: String) = settings[key]
        override fun saveSetting(key: String, value: String) { settings[key] = value }
        override suspend fun profiles() = ProfileSource { File(resources!!, it).takeIf { f -> f.isFile }?.readText() }
        override suspend fun slice(job: SliceJob, onLog: (String) -> Unit): SliceRun = run(job)
        lateinit var studio: Studio
        fun run(job: SliceJob): SliceRun {
            jobs += job
            val dir = kotlin.io.path.createTempDirectory("pandy-flow").toFile()
            for ((name, bytes) in job.resolvedFiles(studio.library!!)) File(dir, name).writeBytes(bytes)
            val started = System.currentTimeMillis()
            val extra = ArrayList<String>()
            val pb = ProcessBuilder()
            if (engineId == "orca") {
                // OrcaSlicer resolves presets through its user registry (pandy-studio-orca engine/orca/smoke.py): a
                // version on each preset, the release's caches under system/, the job's presets linked as user presets.
                val home = File(dir, "home"); val data = File(home, "data"); val system = File(data, "system").apply { mkdirs() }
                File(cli!!.parentFile, "resources/profiles").listFiles { f -> f.name.endsWith(".opc") }!!.forEach { it.copyTo(File(system, it.name)) }
                for (f in dir.listFiles { f -> f.name.endsWith(".json") }!!) {
                    val o = Json.parseToJsonElement(f.readText()) as JsonObject
                    f.writeText(JsonObject(o + ("version" to JsonPrimitive(ORCA_VERSION))).toString())
                    val kind = when { f.name == "machine.json" -> "machine"; f.name == "process.json" -> "process"; else -> "filament" }
                    val name = (o["name"] as JsonPrimitive).content
                    File(data, "user/default/$kind/$name.json").apply { parentFile.mkdirs(); java.nio.file.Files.createSymbolicLink(toPath(), f.toPath()) }
                }
                File(home, "runtime").mkdirs()
                pb.environment().putAll(mapOf("HOME" to home.path, "LC_ALL" to "C", "XDG_RUNTIME_DIR" to File(home, "runtime").path))
                extra += listOf("--strict", "--datadir", data.path)
            }
            val p = pb.command(listOf(cli!!.path) + job.arguments().let { it.dropLast(1) + extra + it.last() } + listOf("--outputdir", dir.path)).directory(dir)
                .redirectErrorStream(true).redirectOutput(File(dir, "log.txt")).start()
            try { assertTrue(p.waitFor(10, TimeUnit.MINUTES), "the slicer finished") } finally { if (p.isAlive) p.destroyForcibly().waitFor() }
            val out = File(dir, SliceJob.OUTPUT).takeIf { it.isFile }?.readBytes()
            val outcome = SliceOutcome.parse(File(dir, "result.json").takeIf { it.isFile }?.readText())
            return SliceRun(outcome, p.exitValue(), out, System.currentTimeMillis() - started, File(dir, "log.txt").readLines().takeLast(40), dir)
        }
    }

    companion object {
        const val ORCA_VERSION = "2.5.0"
        /** enum NozzleVolumeType in both engines' PrintConfig.hpp. */
        val VOLUME_TYPE_NUMBERS = mapOf("Standard" to 0, "High Flow" to 1, "TPU High Flow" to 3, "E3D High Flow" to 5)
    }

    private val scope = CoroutineScope(SupervisorJob() + Executors.newSingleThreadExecutor().asCoroutineDispatcher())

    private fun studio(printer: String, process: String, filaments: Int = 1): Pair<Studio, Desktop> = runBlocking {
        assumeTrue("the $engineId command line and resources are set", cli?.canExecute() == true && resources?.isDirectory == true)
        val host = Desktop()
        val s = Studio(host, scope); host.studio = s
        s.load(printer).join()
        assertNull(s.loadError, s.loadError)
        assertEquals(printer, s.printer?.name)
        s.processes.firstOrNull { it.name == process }?.let(s::chooseProcess) ?: fail("no process $process")
        if (filaments > 1) s.setFilament(1, s.filaments[0].first)
        s.addSample("cube", Shapes.box(20f, 20f, 10f))
        if (filaments > 1) { s.addSample("cube 2", Shapes.box(20f, 20f, 10f)); s.scene.objects.last().filament = 1; s.invalidate() }
        s to host
    }

    private fun Studio.sliceNow(): SliceState {
        runBlocking(scope.coroutineContext) { slice() }
        val deadline = System.currentTimeMillis() + 15 * 60_000
        while (state is SliceState.Running && System.currentTimeMillis() < deadline) Thread.sleep(100)
        return state
    }

    /** slice_info.config's plate metadata: key -> value. */
    private fun sliceInfo(file: ByteArray): Map<String, String> {
        val xml = Zip.read(file).getValue("Metadata/slice_info.config").decodeToString()
        return Regex("""<metadata key="([^"]+)" value="([^"]*)"""").findAll(xml).associate { it.groupValues[1] to it.groupValues[2] }
    }

    private fun projectSettings(file: ByteArray): JsonObject =
        Json.parseToJsonElement(Zip.read(file).getValue("Metadata/project_settings.config").decodeToString()).jsonObject

    private fun JsonObject.list(key: String) = (get(key) as? JsonArray)?.map { it.jsonPrimitive.content } ?: listOfNotNull(get(key)?.jsonPrimitive?.content)

    /**
     * The value a filament preset gives [key] for the extruder variant [variant] ("Direct Drive High Flow"): Bambu's
     * filament presets keep one value per variant, in filament_extruder_variant order.
     */
    private fun Studio.filamentValue(key: String, variant: String, slot: Int = 0): String {
        val f = filaments[slot].first
        val variants = (f["filament_extruder_variant"] as Setting.Many).values
        val values = (f[key] as Setting.Many).values
        val i = variants.indexOf(variant)
        assertTrue(i >= 0, "${f.name} has a $variant variant ($variants)")
        return values[i]
    }

    private fun check(printer: String, process: String, types: List<String>?, filaments: Int = 1) {
        val (s, host) = studio(printer, process, filaments)
        // Two filaments: one on each extruder, so both nozzles' variants are sliced.
        if (filaments == 2) { s.set("filament_map_mode", Setting.One("Manual")); s.set("filament_map", Setting.Many(listOf("1", "2"))) }
        s.setConnectedNozzles(printer, types, "desktop")
        val done = s.sliceNow() as? SliceState.Done ?: fail("slice: ${s.state}")
        val expected = types ?: List(types?.size ?: ((s.printer!!["nozzle_diameter"] as? Setting.Many)?.values?.size ?: 1)) { "Standard" }
        val sent = host.jobs.last().nozzleVolumeTypes
        if (types == null || types.all { it == "Standard" }) assertNull(sent, "standard nozzles: the job is unchanged") else assertEquals(types, sent)
        assertEquals(sent, done.nozzleVolumeTypes)
        val file = done.run.sliced!!
        val project = projectSettings(file)
        // Without the option OrcaSlicer 2.5.0 records one "Standard" for the X2D's two extruders, as it always has.
        if (sent == null) assertTrue(project.list("nozzle_volume_type").all { it == "Standard" }, project.list("nozzle_volume_type").toString())
        else assertEquals(expected, project.list("nozzle_volume_type"), "the settings recorded in the file")
        val kinds = project.list("extruder_type")
        // Bambu's printer compares these with its nozzles (bbs_3mf.cpp writes them from the sliced config).
        // slice_info.config keeps the NozzleVolumeType numbers (PrintConfig.hpp, the same in both engines), one per extruder.
        val info = sliceInfo(file)
        println("$engineId $printer $types: slice_info=$info")
        if (sent == null) assertTrue(info.getValue("nozzle_volume_type").split(' ').all { it == "0" }, "slice_info says Standard: $info")
        else assertEquals(expected.joinToString(" ") { VOLUME_TYPE_NUMBERS.getValue(it).toString() }, info["nozzle_volume_type"], "slice_info's nozzle_volume_type ($info)")
        // The G-code's config block holds what was sliced with: each filament its extruder's variant and that variant's values.
        val gcode = gcodeConfig(file)
        if (sent == null) assertTrue(gcode.values("nozzle_volume_type").all { it == "Standard" }, gcode["nozzle_volume_type"])
        else assertEquals(expected, gcode.values("nozzle_volume_type"), "the G-code's nozzle_volume_type")
        val sliced = gcode.values("filament_extruder_variant")
        val speeds = gcode.values("filament_max_volumetric_speed")
        assertEquals(filaments, sliced.size, "one variant per filament: $sliced")
        for (slot in 0 until filaments) {
            val extruder = if (expected.size > 1) gcode.values("filament_map")[slot].toInt() - 1 else 0
            val variant = "${kinds.getOrElse(extruder) { "Direct Drive" }} ${expected[extruder]}"
            assertEquals(variant, sliced[slot], "filament ${slot + 1} on extruder ${extruder + 1}")
            assertEquals(s.filamentValue("filament_max_volumetric_speed", variant, slot).toDouble(), speeds[slot].toDouble(), 1e-6,
                "filament ${slot + 1}'s max volumetric speed is its $variant value")
        }
    }

    /** The settings block at the end of plate_1.gcode ("; key = value"), quotes removed. */
    private fun gcodeConfig(file: ByteArray): Map<String, String> =
        Regex("""^; ([a-z0-9_]+) = (.*)$""", RegexOption.MULTILINE).findAll(Zip.read(file).getValue("Metadata/plate_1.gcode").decodeToString())
            .associate { it.groupValues[1] to it.groupValues[2].trim() }

    /** A list value: numbers and enums are written "a,b", strings "\"a\";\"b\"". */
    private fun Map<String, String>.values(key: String) = getValue(key).split(';', ',').map { it.trim().removeSurrounding("\"") }

    @Test fun x2dWithTwoHighFlowNozzles() = check("Bambu Lab X2D 0.4 nozzle", "0.20mm Standard @BBL X2D", listOf("High Flow", "High Flow"))

    @Test fun x2dWithHighFlowLeftAndStandardRight() =
        check("Bambu Lab X2D 0.4 nozzle", "0.20mm Standard @BBL X2D", listOf("High Flow", "Standard"), filaments = 2)

    @Test fun x2dWithStandardNozzlesSlicesAsBefore() = check("Bambu Lab X2D 0.4 nozzle", "0.20mm Standard @BBL X2D", null)

    @Test fun singleNozzleHighFlow() = check("Bambu Lab X1 Carbon 0.4 nozzle", "0.20mm Standard @BBL X1C", listOf("High Flow"))

    @Test fun h2dWithHighFlowNozzles() = check("Bambu Lab H2D 0.4 nozzle", "0.20mm Standard @BBL H2D", listOf("High Flow", "High Flow"))
}
