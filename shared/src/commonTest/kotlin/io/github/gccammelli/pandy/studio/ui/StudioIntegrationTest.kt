// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.ApiException
import io.github.gccammelli.pandy.LanConfig
import io.github.gccammelli.pandy.Repo
import io.github.gccammelli.pandy.CONTROL_BLOCKED
import io.github.gccammelli.pandy.Entity
import io.github.gccammelli.pandy.FakeHomeAssistant
import io.github.gccammelli.pandy.Printer
import io.github.gccammelli.pandy.printers
import io.github.gccammelli.pandy.ui.debugDownload
import io.github.gccammelli.pandy.loadedSpools
import io.github.gccammelli.pandy.nozzleFlowLabel
import io.github.gccammelli.pandy.nozzleVolumeTypes
import io.github.gccammelli.pandy.studio.io.SceneObject
import io.github.gccammelli.pandy.studio.io.Stl
import io.github.gccammelli.pandy.studio.io.ThreeMf
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.EngineInfo
import io.github.gccammelli.pandy.studio.studio.Studio
import io.github.gccammelli.pandy.ui.Nav
import io.github.gccammelli.pandy.ui.Screen
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Studio inside Pandy: getting the slicer, files opened with Pandy, and printing a sliced plate. */
class StudioIntegrationTest {
    private val sha = "ab".repeat(32)
    private fun release(name: String = PLUGIN_ASSET, digest: String? = "sha256:$sha", size: Long = 92_000_000,
                        url: String = "https://github.com/gccammelli/pandy-slicer-plugin/releases/download/v1.0.0/$PLUGIN_ASSET") =
        """{"tag_name":"v1.0.0","assets":[{"name":"notes.txt","browser_download_url":"https://example.invalid/notes.txt","size":3},
            {"name":"$name","browser_download_url":"$url","size":$size${digest?.let { ""","digest":"$it"""" } ?: ""}}]}"""

    // ---------- Get the slicer ----------

    @Test fun thePluginComesFromTheReleaseWithItsChecksumAndSize() =
        assertEquals(PluginDownload("https://github.com/gccammelli/pandy-slicer-plugin/releases/download/v1.0.0/$PLUGIN_ASSET", sha, 92_000_000, "v1.0.0"), pluginDownload(release()))

    @Test fun aReleaseWithoutThePluginOrThatCannotBeReadIsNotInstalled() {
        assertEquals("The slicer isn't published yet.", assertFailsWith<ApiException> { pluginDownload(release(name = "other.apk")) }.message)
        assertEquals("The slicer isn't published yet.", assertFailsWith<ApiException> { pluginDownload("""{"tag_name":"v1"}""") }.message)
        assertFailsWith<ApiException> { pluginDownload("<html>rate limited</html>") }
    }

    @Test fun aPluginWithoutAChecksumIsNotInstalled() {
        for (digest in listOf(null, "", "sha256:abc", "sha512:$sha$sha", "sha256:${"zz".repeat(32)}")) {
            assertTrue("checksum" in assertFailsWith<ApiException>("$digest") { pluginDownload(release(digest = digest)) }.message!!)
        }
        assertEquals(sha, pluginDownload(release(digest = "sha256:${sha.uppercase()}")).sha256)
    }

    @Test fun aPluginOfAnImplausibleSizeIsNotInstalled() {
        for (size in listOf(0L, -1L, PLUGIN_MAX_BYTES + 1)) assertTrue("size" in assertFailsWith<ApiException> { pluginDownload(release(size = size)) }.message!!)
        assertEquals(PLUGIN_MAX_BYTES, pluginDownload(release(size = PLUGIN_MAX_BYTES)).size)
    }

    @Test fun aPluginFromOutsideTheProjectsReleasesIsOnlyTakenByDebugBuilds() {
        for (url in listOf("http://github.com/gccammelli/pandy-slicer-plugin/releases/download/v1/$PLUGIN_ASSET", "https://github.com/someone/pandy-slicer-plugin/releases/download/v1/$PLUGIN_ASSET",
            "https://github.com.example.invalid/gccammelli/pandy-slicer-plugin/releases/download/v1/$PLUGIN_ASSET", "http://127.0.0.1:8765/$PLUGIN_ASSET", "")) {
            assertTrue("outside GitHub" in assertFailsWith<ApiException>(url) { pluginDownload(release(url = url)) }.message!!)
        }
        assertEquals("http://127.0.0.1:8765/$PLUGIN_ASSET", pluginDownload(release(url = "http://127.0.0.1:8765/$PLUGIN_ASSET"), anyHost = true).url)
    }

    // ---------- Open with Pandy ----------

    private val stl = Stl.writeBinary(Shapes.box(10f, 10f, 10f))
    private val plain3mf = Zip.write(listOf("3D/3dmodel.model" to "<model/>".encodeToByteArray()))
    private val project3mf = Zip.write(listOf("3D/3dmodel.model" to "<model/>".encodeToByteArray(), "Metadata/project_settings.config" to "{}".encodeToByteArray()))

    private fun studio(host: StudioTestHost = StudioTestHost(), preferred: String? = null) = runBlocking { Studio(host, this).also { it.load(preferred).join() } }

    @BeforeTest @AfterTest fun clean() { StudioSession.reset(); Nav.stack.clear(); Nav.tab = 1; debugDownload.value = null }

    @Test fun modelsOpenInStudioAndProjectsInThePrintSheet() {
        Nav.go(Screen.About)
        assertTrue(StudioSession.open("Cube.STL", stl))
        assertEquals(STUDIO_TAB, Nav.tab)
        assertTrue(Nav.stack.isEmpty())
        assertTrue(StudioSession.open("plain.3mf", plain3mf))
        assertEquals(listOf("Cube.STL", "plain.3mf"), StudioSession.pending.map { it.first })
        assertNull(debugDownload.value)

        assertTrue(StudioSession.open("project.3mf", project3mf))
        assertEquals(0, Nav.tab)
        assertEquals("project.3mf", debugDownload.value!!.name)
        assertTrue(debugDownload.value!!.printSheet)
        assertEquals(2, StudioSession.pending.size)

        Nav.tab = 2
        assertFalse(StudioSession.open("notes.pdf", byteArrayOf(1)))
        assertEquals(2, Nav.tab)
    }

    @Test fun sharedFilesWithoutAUsableNameAreNamedByTheirContent() {
        assertEquals("Cube.STL", sharedModelName("Cube.STL", plain3mf))
        assertEquals("part.3mf", sharedModelName("part.3mf", stl))
        assertEquals("1234.3mf", sharedModelName("1234", plain3mf))
        assertEquals("1234.stl", sharedModelName("1234", stl))
        assertEquals("download.bin.3mf", sharedModelName("download.bin", plain3mf))
        assertEquals("notes.pdf", sharedModelName("notes.pdf", plain3mf))
        assertEquals("model.stl", sharedModelName("model", byteArrayOf()))
    }

    @Test fun waitingFilesGoOnThePlateOnceTheProfilesAreLoaded() {
        StudioSession.open("cube.stl", stl)
        StudioSession.open("broken.stl", byteArrayOf(1, 2, 3))
        StudioSession.takePending() // no profiles yet: keeps waiting
        assertEquals(2, StudioSession.pending.size)
        val s = runBlocking { StudioSession.start(StudioTestHost(), null, this).also { StudioSession.takePending() } } // still loading
        assertEquals(2, StudioSession.pending.size)
        StudioSession.takePending()
        assertTrue(StudioSession.pending.isEmpty())
        assertEquals(1, s.scene.objects.size)
        assertTrue(StudioSession.notice!!.startsWith("Couldn't open broken.stl"))
        assertEquals(listOf(StudioScreen.Home, StudioScreen.Plate), StudioSession.nav.stack.toList())
        assertTrue(StudioSession.fullScreen)
        assertEquals(s, StudioSession.start(StudioTestHost(emptyMap()), null))
    }

    @Test fun backLeavesTheEditorBeforeTheApp() {
        Nav.tab = STUDIO_TAB
        StudioSession.nav.go(StudioScreen.Plate); StudioSession.nav.go(StudioScreen.Settings(1))
        Nav.go(Screen.About)
        assertTrue(Nav.back()); assertEquals(StudioScreen.Settings(1), StudioSession.nav.current) // Pandy's own screens first
        assertTrue(Nav.back()); assertEquals(StudioScreen.Plate, StudioSession.nav.current)
        assertTrue(Nav.back()); assertFalse(StudioSession.fullScreen)
        assertFalse(Nav.back())
        StudioSession.nav.go(StudioScreen.Plate)
        Nav.tab = 1
        assertFalse(Nav.back()) // on another tab the editor keeps its place
        assertEquals(StudioScreen.Plate, StudioSession.nav.current)
    }

    @Test fun openInStudioReplacesTheEditorWithTheProjectsPlates() {
        val cube = Shapes.box(10f, 10f, 10f)
        val model = ThreeMf.writePlain(listOf(SceneObject("one", cube, Mat4.translation(100f, 100f, 0f)), SceneObject("two", cube, Mat4.translation(400f, 100f, 0f))))
        val plates = """<config><plate><metadata key="plater_id" value="1"/><model_instance><metadata key="object_id" value="1"/></model_instance></plate>
            <plate><metadata key="plater_id" value="2"/><model_instance><metadata key="object_id" value="2"/></model_instance></plate></config>"""
        val project = Zip.write(Zip.read(model).toList() + listOf("Metadata/model_settings.config" to plates.encodeToByteArray(), "Metadata/project_settings.config" to "{}".encodeToByteArray()))
        val s = runBlocking { StudioSession.start(StudioTestHost(), null, this) }
        s.addSample("leftover", cube)
        // Opened twice, as from the print sheet's "Open in Studio" on another plate: the plates never pile up on one bed.
        repeat(2) {
            StudioSession.open("project.3mf", project, project = false, plate = 2); StudioSession.takePending()
            assertEquals(if (it == 0) listOf("leftover") else listOf("one", "two"), s.scene.allObjects.map { o -> o.name }) // untouched until answered
            StudioSession.answer(true)
        }
        assertEquals(listOf(listOf("one"), listOf("two")), s.scene.plates.map { p -> p.objects.map { it.name } })
        assertEquals(1, s.scene.current)
        assertNull(StudioSession.asking)
        StudioSession.open("cube.stl", stl); StudioSession.takePending(); StudioSession.answer(false) // added: the model joins the plate being edited
        assertEquals(listOf("two", "cube"), s.scene.objects.map { it.name })
        StudioSession.open("project.3mf", project, project = false, plate = 2); StudioSession.takePending(); StudioSession.answer(false) // added: its plates follow, on its plate 2
        assertEquals(listOf(listOf("one"), listOf("two", "cube"), listOf("one"), listOf("two")), s.scene.plates.map { p -> p.objects.map { it.name } })
        assertEquals(3, s.scene.current)
    }

    @Test fun openingAModelOverAnotherAsksAndReplacesIt() {
        val s = runBlocking { StudioSession.start(StudioTestHost(), null, this) }
        StudioSession.open("first.stl", stl); StudioSession.takePending() // an empty editor just opens it
        assertNull(StudioSession.asking)
        assertEquals(listOf("first"), s.scene.allObjects.map { it.name })
        StudioSession.nav.back()

        StudioSession.open("second.stl", stl); StudioSession.takePending()
        assertNotNull(StudioSession.asking)
        assertEquals(listOf("first"), s.scene.allObjects.map { it.name })
        assertEquals(StudioScreen.Home, StudioSession.nav.current)
        StudioSession.answer(null) // closed: nothing opens, nothing is lost
        assertNull(StudioSession.asking)
        assertEquals(listOf("first"), s.scene.allObjects.map { it.name })
        assertEquals(StudioScreen.Home, StudioSession.nav.current)

        StudioSession.open("second.stl", stl); StudioSession.takePending(); StudioSession.answer(true)
        assertEquals(listOf("second"), s.scene.allObjects.map { it.name })
        assertEquals(1, s.scene.plates.size)
        assertEquals(StudioScreen.Plate, StudioSession.nav.current)

        // A file that can't be read replaces nothing; of several, the first that opens replaces and the rest join it.
        StudioSession.nav.back()
        StudioSession.open("broken.stl", byteArrayOf(1, 2, 3)); StudioSession.takePending(); StudioSession.answer(true)
        assertEquals(listOf("second"), s.scene.allObjects.map { it.name })
        assertTrue(StudioSession.notice!!.startsWith("Couldn't open broken.stl"))
        assertEquals(StudioScreen.Home, StudioSession.nav.current) // nothing opened: they stay where they were
        StudioSession.open("broken.stl", byteArrayOf(1, 2, 3)); StudioSession.open("third.stl", stl); StudioSession.takePending()
        StudioSession.nav.go(StudioScreen.Plate); StudioSession.nav.go(StudioScreen.Settings()) // from the plate's settings, back to the plate
        StudioSession.open("fourth.stl", stl); StudioSession.takePending() // arrives while the question waits: goes with its answer
        StudioSession.answer(true)
        assertEquals(listOf("third", "fourth"), s.scene.allObjects.map { it.name })
        assertEquals(listOf(StudioScreen.Home, StudioScreen.Plate), StudioSession.nav.stack.toList())

        // A sample is opened the same way.
        StudioSession.offer(s, StudioSession.nav) { replace -> s.addSample("Cube", Shapes.box(10f, 10f, 10f), replace); true }
        assertEquals(2, s.scene.allObjects.size)
        StudioSession.answer(true)
        assertEquals(listOf("Cube"), s.scene.allObjects.map { it.name })
    }

    @Test fun openingReplacesTheProjectOnceAFileOpensAndAddingJoinsIt() = runBlocking {
        val host = StudioTestHost()
        val s = Studio(host, this).also { it.load().join() }
        val nav = StudioNav()
        assertEquals("0 models on 1 plate", projectSummary(s))
        openProject(host, s, nav); addToProject(host, s, nav) // the picker is closed without a file: nothing happens
        assertTrue(s.scene.allObjects.isEmpty()); assertEquals(StudioScreen.Home, nav.current)
        host.picked = listOf("first.stl" to stl)
        openProject(host, s, nav)
        assertEquals(listOf("first"), s.scene.allObjects.map { it.name }); assertEquals(StudioScreen.Plate, nav.current)
        s.addPlate() // an empty plate is not counted
        assertEquals("1 model on 1 plate", projectSummary(s))
        host.picked = listOf("second.stl" to stl)
        nav.back(); addToProject(host, s, nav)
        assertEquals(listOf("first", "second"), s.scene.allObjects.map { it.name }); assertEquals(StudioScreen.Plate, nav.current)
        assertEquals("2 models on 2 plates", projectSummary(s))
        // Another file opened in its place: the unreadable one is reported and replaces nothing, the next one does.
        host.picked = listOf("broken.stl" to byteArrayOf(1, 2, 3))
        nav.back(); openProject(host, s, nav)
        assertEquals(2, s.scene.allObjects.size); assertEquals(StudioScreen.Home, nav.current)
        assertTrue(StudioSession.notice!!.startsWith("Couldn't open broken.stl"))
        host.picked = listOf("broken.stl" to byteArrayOf(1, 2, 3), "third.stl" to stl, "fourth.stl" to stl)
        openProject(host, s, nav)
        assertEquals(listOf("third", "fourth"), s.scene.allObjects.map { it.name }); assertEquals(1, s.scene.plates.size)
        assertNull(StudioSession.asking)
        // A question still waiting for an answer was about the project that is replaced: it goes with it.
        StudioSession.offer(s, nav, listOf(Triple("late.stl", stl, 1)))
        assertNotNull(StudioSession.asking)
        host.picked = listOf("fifth.stl" to stl)
        openProject(host, s, nav)
        assertNull(StudioSession.asking); assertEquals(listOf("fifth"), s.scene.allObjects.map { it.name })
        StudioSession.notice = null
    }

    @Test fun filesThatOpenAreRememberedAndOpenAgainFromTheList() = runBlocking {
        val kept = mutableMapOf<String, ByteArray>()
        val host = object : io.github.gccammelli.pandy.studio.Platform by StudioTestHost() {
            var picked = listOf<Pair<String, ByteArray>>()
            override suspend fun pickModels() = picked
            override fun saveFile(id: String, bytes: ByteArray): Boolean { kept[id] = bytes; return true }
            override fun readFile(id: String) = kept[id]
            override fun deleteFile(id: String) { kept.remove(id) }
        }
        val s = Studio(host, this).also { it.load().join() }
        val nav = StudioNav()
        // Before Studio has a list (it starts with the session), opening a recent file says it is gone, and nothing breaks.
        openRecent(s, nav, RecentFile("1-a.stl", "a.stl", 1, 3))
        assertEquals("a.stl is no longer kept on this phone. Open it from its file again.", StudioSession.notice)
        StudioSession.recents = Recents(host) { 1000 }
        host.picked = listOf("first.stl" to stl, "broken.stl" to byteArrayOf(1, 2, 3))
        openProject(host, s, nav) // opened: remembered; unreadable: not
        host.picked = listOf("second.stl" to stl)
        nav.back(); addToProject(host, s, nav) // added: remembered too
        assertEquals(listOf("second.stl", "first.stl"), StudioSession.recents!!.files.map { it.name })
        // From the list it opens as the project, in place of what was open.
        nav.back(); openRecent(s, nav, StudioSession.recents!!.files.last())
        assertEquals(listOf("first"), s.scene.allObjects.map { it.name }); assertEquals(StudioScreen.Plate, nav.current); assertNull(StudioSession.notice)
        // A kept copy that no longer opens is reported like any other file, and the project stays.
        val bad = RecentFile("9-bad.stl", "bad.stl", 9, 3); kept[bad.id] = byteArrayOf(1, 2, 3)
        nav.back(); openRecent(s, nav, bad)
        assertEquals(listOf("first"), s.scene.allObjects.map { it.name }); assertEquals(StudioScreen.Home, nav.current)
        assertTrue(StudioSession.notice!!.startsWith("Couldn't open bad.stl"))
        StudioSession.reset(); StudioSession.notice = null
        assertNull(StudioSession.recents)
    }

    @Test fun pickedFilesAreAddedAndFailuresReported() = runBlocking {
        val host = StudioTestHost()
        val s = Studio(host, this).also { it.load().join() }
        assertFalse(pickModels(host, s))
        host.picked = listOf("cube.stl" to stl, "project.3mf" to project3mf)
        assertTrue(pickModels(host, s))
        assertEquals(1, s.scene.objects.size)
        assertTrue(StudioSession.notice!!.startsWith("Couldn't open project.3mf"))
        host.picked = listOf("cube.stl" to stl)
        assertTrue(pickModels(host, s))
        assertNull(StudioSession.notice)
    }

    // ---------- The plate's printer and filaments ----------

    @Test fun studioStartsWithTheConnectedPrinterUnlessTheUserChoseAnother() {
        assertEquals("Bambu Lab X1 Carbon 0.4 nozzle", studio().printer!!.name)
        assertEquals("Bambu Lab A1 mini 0.4 nozzle", studio(preferred = "Bambu Lab A1 mini 0.4 nozzle").printer!!.name)
        assertEquals("Bambu Lab X1 Carbon 0.4 nozzle", studio(preferred = "Bambu Lab H2D 0.4 nozzle").printer!!.name)
        val chosen = StudioTestHost().apply { settings["printer"] = "Bambu Lab X1 Carbon 0.4 nozzle" }
        assertEquals("Bambu Lab X1 Carbon 0.4 nozzle", studio(chosen, "Bambu Lab A1 mini 0.4 nozzle").printer!!.name)
        assertEquals(EngineInfo("02.08.02.61", "e", "r"), studio().engine)
    }

    @Test fun aFailedLoadIsReportedAndCanBeRetried() {
        val host = StudioTestHost(emptyMap())
        val s = studio(host)
        assertTrue(s.loadError != null && s.library == null)
        runBlocking { Studio(StudioTestHost(), this).also { it.load().join(); assertNull(it.loadError) } }
    }

    @Test fun thePlatesFilamentsAreTheOnesItsObjectsUse() {
        val s = studio()
        assertEquals(listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#00AE42")), s.usedFilaments())
        s.setFilament(1, s.filamentChoices.first { it.name.startsWith("Bambu PETG") }, "#112233")
        s.addFile("cube.stl", stl)
        assertEquals(listOf("1"), s.usedFilaments().map { it["id"] })
        s.scene.objects.single().filament = 1
        assertEquals(listOf(mapOf("id" to "2", "type" to "PETG", "color" to "#112233")), s.usedFilaments())
    }

    // ---------- Print ----------

    /** The ready demo printer with its AMS removed; each holder is an entity id with its state json, or null for one whose state has not arrived. */
    private fun externalOnly(vararg holders: Pair<String, String?>): Printer = printer(external = holders.toList())

    @Test fun anUnmatchedOneFilamentPlateFallsBackOnlyToAHolderThatCanBeTheOne() {
        val print = plate(filament(1, "PETG", "#000000"))
        val set = """{"type":"PLA","color":"#FF8000"}"""
        // One holder (an A1 whose spool may simply not be set): it prints from it, as before.
        assertEquals(listOf(254), studioTrays(print, externalOnly("sensor.ext1" to set)))
        // Two holders, only Ext 2 reporting: Ext 2 (255), never the silent Ext 1's 254.
        assertEquals(listOf(255), studioTrays(print, externalOnly("sensor.ext1" to null, "sensor.ext2" to set)))
        assertEquals(listOf(255), studioMapping(print, externalOnly("sensor.ext1" to null, "sensor.ext2" to set)))
        // Two holders, both reporting, or neither: no guess.
        assertEquals(listOf(-1), studioTrays(print, externalOnly("sensor.ext1" to set, "sensor.ext2" to set)))
        assertEquals(listOf(-1), studioTrays(print, externalOnly("sensor.ext1" to null, "sensor.ext2" to null)))
        assertNull(studioMapping(print, externalOnly("sensor.ext1" to null, "sensor.ext2" to null)))
    }

    @Test fun aPickThatIsNoLongerLoadedStopsTheSendEvenWhenTheFallbackLandsOnItsTray() {
        val print = plate(filament(1, "PETG", "#000000"))
        val orange = """{"type":"PLA","color":"#FF8000"}"""
        val pick = PickedSpool(255, "PLA", 0xFFFF8000)
        assertTrue(studioPicksHold(print, externalOnly("sensor.ext1" to orange, "sensor.ext2" to orange), mapOf(0 to pick)))
        // Ext 1 goes silent and Ext 2 is emptied: the fallback is 255 again, but the picked orange PLA is gone.
        val now = externalOnly("sensor.ext1" to null, "sensor.ext2" to """{"type":"","empty":"true"}""")
        assertEquals(listOf(255), studioTrays(print, now, mapOf(0 to pick)))
        assertFalse(studioPicksHold(print, now, mapOf(0 to pick)))
        assertTrue(studioPicksHold(print, now, emptyMap()))
        requireStudioPicks(print, now, emptyMap()) // no pick: nothing to stop
        assertFailsWith<ApiException> { requireStudioPicks(print, now, mapOf(0 to pick)) }
    }

    @Test fun sendingRefusesAStalePickBeforeUploading() = runBlocking {
        val print = plate(filament(1, "PETG", "#000000"))
        val now = externalOnly("sensor.ext1" to null, "sensor.ext2" to """{"type":"","empty":"true"}""")
        val before = Repo.state.value
        Repo.state.value = before.copy(printers = listOf(now))
        try {
            val e = assertFailsWith<ApiException> {
                sendStudioPrint(print, now.serial, LanConfig("172.20.0.5", now.serial, "code", "X1C"), false, false, false, mapOf(0 to PickedSpool(255, "PLA", 0xFFFF8000)))
            }
            assertEquals("The loaded filament has changed. Review the print and try again.", e.message)
        } finally { Repo.state.value = before }
    }

    @Test fun aPickThatHoldsIsUploadedAndRecheckedBeforeTheStart() = runBlocking {
        // Both holders loaded with orange PLA, Ext 2 picked for a PETG plate: the checks pass and the plate is uploaded.
        // While it uploads Ext 2 is emptied, so the recheck after the upload refuses the start.
        val orange = """{"type":"PLA","color":"#FF8000"}"""
        val now = externalOnly("sensor.ext1" to orange, "sensor.ext2" to orange)
        val emptied = externalOnly("sensor.ext1" to orange, "sensor.ext2" to """{"type":"","empty":"true"}""")
        val print = plate(filament(1, "PETG", "#000000"))
        val pick = mapOf(0 to PickedSpool(255, "PLA", 0xFFFF8000))
        assertEquals(listOf(255), studioMapping(print, now, pick))
        val before = Repo.state.value
        val uploads = mutableListOf<String>()
        val storage = object : io.github.gccammelli.pandy.PrinterStorage {
            override suspend fun list(dir: String) = emptyList<io.github.gccammelli.pandy.FileEntry>()
            override suspend fun read(path: String, offset: Long, length: Int) = ByteArray(0)
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) {
                uploads += path
                Repo.state.value = before.copy(printers = listOf(emptied))
            }
        }
        Repo.state.value = before.copy(printers = listOf(now))
        try {
            val e = assertFailsWith<ApiException> { sendStudioPrint(print, now.serial, LanConfig("172.20.0.5", now.serial, "code", "X1C"), false, false, false, pick) { storage } }
            assertEquals(1, uploads.size)
            assertEquals("The loaded filament has changed. Review the print and try again.", e.message)
        } finally { Repo.state.value = before }
    }

    @Test fun aP2sStudioPrintStartsFromTheUsbCacheUrlAndAnX1cKeepsTheSdcardOne() = runBlocking {
        val before = Repo.state.value
        val storage = object : io.github.gccammelli.pandy.PrinterStorage {
            override suspend fun list(dir: String) = emptyList<io.github.gccammelli.pandy.FileEntry>()
            override suspend fun read(path: String, offset: Long, length: Int) = ByteArray(0)
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) {}
        }
        try {
            for ((model, prefix) in listOf("P2S" to "file:///usb/cache/", "X1C" to "cache/")) {
                val now = printer(model)
                val started = mutableListOf<String>()
                Repo.state.value = before.copy(printers = listOf(now))
                sendStudioPrint(plate(filament(1, "PLA", "#FFFFFF"), preset = if (model == "P2S") "Bambu Lab P2S 0.4 nozzle" else "Bambu Lab X1 Carbon 0.4 nozzle"), now.serial, LanConfig("172.20.0.5", now.serial, "code", model), false, false, false,
                    emptyMap(), { _, path, _ -> started += path }) { storage }
                assertTrue(started.single().startsWith(prefix), "$model: $started")
            }
        } finally { Repo.state.value = before }
    }

    private fun printer(model: String = "X1C", vararg change: Pair<String, String>, external: List<Pair<String, String?>>? = null): Printer = runBlocking {
        val backend = FakeHomeAssistant(model)
        val changes = mapOf("sensor.print_status" to "idle") + change
        // The demo printer doesn't report every sensor a real one can: those get an entity of their own.
        val demo = backend.printers().single()
        val info = demo.copy(ids = changes.keys.associateWith { "test.${it.substringAfter('.')}" } + demo.ids)
        val json = kotlinx.serialization.json.Json
        val states = Printer(demo, emptyMap()).entityIds.distinct().associateWith { id ->
            val e = json.parseToJsonElement(backend.get("/api/states/$id")).jsonObject
            Entity(id, (e["state"] as kotlinx.serialization.json.JsonPrimitive).content, e["attributes"] as JsonObject)
        } + changes.map { (key, state) -> info.ids.getValue(key).let { it to Entity(it, state, JsonObject(emptyMap())) } }
        if (external == null) Printer(info, states)
        else Printer(info.copy(ams = emptyList(), external = external.map { it.first }),
            states + external.mapNotNull { (id, attrs) -> attrs?.let { id to Entity(id, "PLA", json.parseToJsonElement(it).jsonObject) } })
    }

    private fun plate(vararg filaments: Map<String, String>, preset: String = "Bambu Lab X1 Carbon 0.4 nozzle") = StudioPrint(byteArrayOf(1), "Cube", preset, filaments.toList())
    private fun filament(id: Int, type: String, color: String) = mapOf("id" to "$id", "type" to type, "color" to color)
    private fun hex(color: Long) = "#" + (color and 0xFFFFFF).toString(16).padStart(6, '0').uppercase()

    @Test fun aPlateOnlyPrintsOnAReadyPrinterOfTheModelAndNozzleItWasSlicedFor() {
        val print = plate(filament(1, "PLA", "#FFFFFF"))
        assertNull(studioPrintBlock(print, printer()))
        assertEquals(io.github.gccammelli.pandy.H3C_PRINT_BLOCK, studioPrintBlock(print, printer("H3C")))
        val name = printer().name
        assertEquals("$name is offline.", studioPrintBlock(print, printer("X1C", "binary_sensor.online" to "off")))
        assertEquals("$name is busy.", studioPrintBlock(print, printer("X1C", "sensor.print_status" to "running")))
        assertEquals("$name is busy.", studioPrintBlock(print, printer("X1C", "sensor.print_status" to "pause")))
        assertEquals(CONTROL_BLOCKED, studioPrintBlock(print, printer("X1C", "binary_sensor.developer_lan_mode" to "off", "binary_sensor.mqtt_encryption" to "on")))
        assertEquals("This plate was sliced for X1 Carbon 0.4 nozzle, and $name is a X1 Carbon 0.6 nozzle. Choose that printer in Studio and slice again.",
            studioPrintBlock(print, printer("X1C", "sensor.nozzle_diameter" to "0.6")))
        assertTrue(studioPrintBlock(plate(filament(1, "PLA", "#FFFFFF"), preset = "Bambu Lab A1 mini 0.4 nozzle"), printer())!!.startsWith("This plate was sliced for A1 mini 0.4 nozzle"))
    }

    @Test fun aPrinterThatHasNotReportedItsStateOrNozzleIsNotAssumedReady() {
        val print = plate(filament(1, "PLA", "#FFFFFF"))
        val name = printer().name
        for (unknown in listOf("unknown", "unavailable")) {
            assertEquals("Pandy doesn't know yet what $name is doing. Try again in a moment.", studioPrintBlock(print, printer("X1C", "sensor.print_status" to unknown)))
            assertEquals("Pandy doesn't know $name's nozzle size yet. Try again in a moment.", studioPrintBlock(print, printer("X1C", "sensor.nozzle_diameter" to unknown)))
        }
        assertEquals("Pandy doesn't know $name's nozzle size yet. Try again in a moment.", studioPrintBlock(print, printer("X1C", "sensor.nozzle_diameter" to "big")))
    }

    // ---------- Nozzle flow (issue #142) ----------

    private val x2d = "Bambu Lab X2D 0.4 nozzle"
    private fun x2d(left: String?, right: String?, vararg more: Pair<String, String>) =
        printer("X2D", *(listOfNotNull(left?.let { "sensor.left_nozzle_type" to it }, right?.let { "sensor.right_nozzle_type" to it }) + more).toTypedArray())

    @Test fun thePrintersNozzleFlowTypesAreReadLeftFirst() {
        assertEquals(listOf("High Flow", "Standard"), nozzleVolumeTypes(x2d("high_flow_hardened_steel", "hardened_steel")))
        assertEquals(listOf("Standard", "TPU High Flow"), nozzleVolumeTypes(x2d("stainless_steel", "tpu_high_flow")))
        assertEquals(listOf("E3D High Flow", "High Flow"), nozzleVolumeTypes(x2d("e3d_high_flow_hardened_steel", "high_flow_tungsten_carbide")))
        assertNull(nozzleVolumeTypes(x2d("high_flow_hardened_steel", null)), "one side unreported")
        assertNull(nozzleVolumeTypes(x2d("high_flow_hardened_steel", "unknown")))
        assertNull(nozzleVolumeTypes(x2d("HZ01", "hardened_steel")), "a code Pandy doesn't know")
        // Like Bambu Studio: a 0.2 mm nozzle is sliced as Standard, and so is every X1E.
        assertEquals(listOf("Standard", "High Flow"), nozzleVolumeTypes(x2d("high_flow_hardened_steel", "high_flow_hardened_steel", "sensor.left_nozzle_diameter" to "0.2")))
        assertEquals(listOf("High Flow"), nozzleVolumeTypes(printer("X1C", "sensor.nozzle_type" to "high_flow_hardened_steel")))
        assertEquals(listOf("Standard"), nozzleVolumeTypes(printer("X1C", "sensor.nozzle_type" to "hardened_steel")))
        assertEquals(listOf("Standard"), nozzleVolumeTypes(printer("X1C", "sensor.nozzle_type" to "high_flow_hardened_steel", "sensor.nozzle_diameter" to "0.2")))
        assertNull(nozzleVolumeTypes(printer("X1C", "sensor.nozzle_type" to "unknown")))
        assertNull(nozzleVolumeTypes(printer("X1C", "sensor.nozzle_type" to "high_flow_hardened_steel", "sensor.nozzle_diameter" to "unavailable")),
            "without its size a High Flow nozzle might be a 0.2 mm one, sliced as Standard")
        assertEquals(listOf("Standard"), nozzleVolumeTypes(printer("X1C", "sensor.nozzle_type" to "hardened_steel", "sensor.nozzle_diameter" to "unavailable")),
            "a Standard one is Standard at any size")
        assertEquals(listOf("Standard"), nozzleVolumeTypes(printer("X1E", "sensor.nozzle_type" to "high_flow_hardened_steel")))
        assertNull(nozzleVolumeTypes(printer("H2C", "sensor.left_nozzle_type" to "high_flow_hardened_steel", "sensor.right_nozzle_type" to "hardened_steel")))
    }

    @Test fun flowLabelsSayWhatDiffers() {
        assertNull(nozzleFlowLabel(null)); assertNull(nozzleFlowLabel(listOf("Standard", "Standard")))
        assertEquals("High Flow", nozzleFlowLabel(listOf("High Flow", "High Flow")))
        assertEquals("High Flow", nozzleFlowLabel(listOf("High Flow")))
        assertEquals("High Flow left, Standard right", nozzleFlowLabel(listOf("High Flow", "Standard")))
        assertEquals("HF", nozzleFlowLabel(listOf("High Flow", "High Flow"), short = true))
        assertEquals("HF right", nozzleFlowLabel(listOf("Standard", "High Flow"), short = true))
        assertEquals("E3D HF left, TPU HF right", nozzleFlowLabel(listOf("E3D High Flow", "TPU High Flow"), short = true))
    }

    @Test fun aPlateIsOnlySentToNozzlesOfTheFlowItWasSlicedFor() {
        val pla = filament(1, "PLA", "#FFFFFF")
        val hf = StudioPrint(byteArrayOf(1), "Cube", x2d, listOf(pla), listOf("High Flow", "High Flow"))
        val standard = plate(pla, preset = x2d)
        val name = x2d(null, null).name
        assertNull(studioPrintBlock(hf, x2d("high_flow_hardened_steel", "high_flow_stainless_steel")))
        assertEquals("This plate was sliced for High Flow nozzles, and $name has High Flow left, Standard right nozzles. Slice it again in Studio.",
            studioPrintBlock(hf, x2d("high_flow_hardened_steel", "hardened_steel")))
        assertEquals("This plate was sliced for Standard nozzles, and $name has High Flow nozzles. Slice it again in Studio.",
            studioPrintBlock(standard, x2d("high_flow_hardened_steel", "high_flow_hardened_steel")))
        assertNull(studioPrintBlock(standard, x2d("hardened_steel", "hardened_steel")))
        // Fail closed: a plate for High Flow waits for the printer to say; a Standard one is sent as before Pandy read the nozzles.
        assertEquals("Pandy doesn't know yet which nozzles $name has. Try again in a moment.", studioPrintBlock(hf, x2d("high_flow_hardened_steel", null)))
        assertNull(studioPrintBlock(standard, x2d(null, null)))
        assertNull(studioPrintBlock(standard, x2d("hardened_steel", null)))
        assertEquals("Pandy doesn't know yet which nozzles $name has. Try again in a moment.", studioPrintBlock(standard, x2d("high_flow_hardened_steel", null)),
            "the nozzle that reported is High Flow: the printer would refuse a Standard plate")
        assertNull(studioPrintBlock(standard, x2d("high_flow_hardened_steel", null, "sensor.left_nozzle_diameter" to "0.2")), "0.2 mm: Standard, as when both report")
        assertNull(studioPrintBlock(plate(pla, preset = "Bambu Lab H2C 0.4 nozzle"),
            printer("H2C", "sensor.left_nozzle_type" to "high_flow_hardened_steel", "sensor.right_nozzle_type" to "hardened_steel")), "the H2C's rack: as before")
        assertNull(studioPrintBlock(plate(pla), printer("X1C", "sensor.nozzle_type" to "unknown")))
        assertNull(studioPrintBlock(plate(pla), printer()), "the demo X1C's hardened steel nozzle")
    }

    @Test fun aSharedProjectIsToldFromAPlainModelBeforeItOpens() {
        assertFalse(StudioSession.isProject("cube.stl", byteArrayOf(1, 2, 3)))
        assertTrue(StudioSession.isProject("broken.3mf", byteArrayOf(1, 2, 3)))
        StudioSession.reset()
        assertTrue(StudioSession.open("broken.3mf", byteArrayOf(1, 2, 3), project = false))
        assertEquals(STUDIO_TAB, Nav.tab)
        StudioSession.reset()
    }

    @Test fun eachFilamentPrintsFromTheLoadedSpoolOfItsTypeAndNearestColour() {
        val p = printer()
        val spools = p.loadedSpools().filter { it.second.known }
        val (tray, spool) = spools.first()
        val other = spools.first { it.second.type != spool.type || it.second.color != spool.color }
        val print = plate(filament(1, spool.type, hex(spool.color)), filament(3, other.second.type, hex(other.second.color)))
        val trays = studioTrays(print, p)
        assertEquals(spool.type to spool.color, p.loadedSpools().first { it.first == trays[0] }.second.let { it.type to it.color })
        assertEquals(other.second.type to other.second.color, p.loadedSpools().first { it.first == trays[1] }.second.let { it.type to it.color })
        // The file's slots are numbered from 1; a slot the plate doesn't use is left unmapped.
        assertEquals(listOf(trays[0], -1, trays[1]), studioMapping(print, p))
    }

    @Test fun aMissingFilamentStopsThePrint() {
        val p = printer()
        val spool = p.loadedSpools().first { it.second.known }.second
        val print = plate(filament(1, spool.type, hex(spool.color)), filament(2, "PA-CF", "#000000"))
        assertEquals(-1, studioTrays(print, p)[1])
        assertTrue(studioTrays(print, p)[0] >= 0)
        assertNull(studioMapping(print, p))
        assertNull(studioMapping(plate(), p))
        assertNull(studioMapping(plate(mapOf("type" to spool.type, "color" to "#FFFFFF")), p))
    }

    @Test fun aChosenSpoolReplacesTheMatchedOneWhileItIsLoaded() {
        val p = printer()
        val spools = p.loadedSpools()
        val (_, spool) = spools.first()
        val print = plate(filament(1, spool.type, hex(spool.color)), filament(2, spool.type, hex(spool.color)))
        val auto = studioTrays(print, p)
        val (other, held) = spools.first { it.first != auto[1] }
        val pick = PickedSpool(other, held.type, held.color)
        assertEquals(listOf(auto[0], other), studioTrays(print, p, mapOf(1 to pick)))
        assertEquals(listOf(auto[0], other), studioMapping(print, p, mapOf(1 to pick)))
        // A spool of another type can be chosen, and one for a filament no spool matches.
        val missing = plate(filament(1, "PA-CF", "#000000"))
        assertNull(studioMapping(missing, p))
        assertEquals(listOf(other), studioMapping(missing, p, mapOf(0 to pick)))
        // A tray that isn't loaded (any more), or that holds another spool now, is not printed from: the match comes back.
        val unloaded = (0..255).first { t -> spools.none { it.first == t } }
        assertEquals(auto, studioTrays(print, p, mapOf(1 to pick.copy(tray = unloaded))))
        assertEquals(auto, studioTrays(print, p, mapOf(1 to pick.copy(color = held.color xor 0xFFFFFF))))
        assertEquals(auto, studioTrays(print, p, mapOf(1 to pick.copy(type = held.type + "-CF"))))
        // ...and such a pick stops a send, which a still-loaded one does not.
        assertTrue(studioPicksHold(print, p, mapOf(1 to pick)))
        assertFalse(studioPicksHold(print, p, mapOf(1 to pick.copy(tray = unloaded))))
        assertFalse(studioPicksHold(print, p, mapOf(1 to pick.copy(color = held.color xor 0xFFFFFF))))
        assertFalse(studioPicksHold(print, p, mapOf(1 to pick.copy(type = held.type + "-CF"))))
        assertFalse(studioPicksHold(print, p, mapOf(5 to pick))) // a pick for a filament the plate doesn't have
    }

    @Test fun anAmsSpoolIsMatchedBeforeTheExternalOne() {
        val p = printer()
        val (_, ext) = p.loadedSpools().first { it.first == 254 }
        assertTrue(p.loadedSpools().any { it.first < 254 && it.second.type == ext.type })
        // The external spool's own colour: still the AMS, which is what the printer feeds from by itself.
        assertTrue(studioTrays(plate(filament(1, ext.type, hex(ext.color))), p).single() < 254)
        assertEquals(listOf(254), studioTrays(plate(filament(1, ext.type, hex(ext.color))), p, mapOf(0 to PickedSpool(254, ext.type, ext.color))))
    }

    @Test fun traysAreNamedAsOnThePrinter() {
        assertEquals("Tool 4", trayLabel(8195, h3c = true))
        assertEquals("Ext 8", trayLabel(248, h3c = true))
        assertEquals("Ext 1", trayLabel(255, h3c = true))
        assertEquals(listOf("AMS A1", "AMS A4", "AMS B1", "AMS D4", "AMS HT A", "AMS HT B", "External spool", "External spool 2", "No matching filament loaded"),
            listOf(0, 3, 4, 15, 128, 129, 254, 255, -1).map(::trayLabel))
    }
}
