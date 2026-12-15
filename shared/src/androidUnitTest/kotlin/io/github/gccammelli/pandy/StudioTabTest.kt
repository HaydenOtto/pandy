package io.github.gccammelli.pandy

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gccammelli.pandy.studio.ui.STUDIO_TAB
import io.github.gccammelli.pandy.studio.ui.StudioPrint
import io.github.gccammelli.pandy.studio.ui.PluginDownload
import io.github.gccammelli.pandy.studio.ui.StudioPrintSheet
import io.github.gccammelli.pandy.studio.ui.studioTrays
import io.github.gccammelli.pandy.studio.ui.trayLabel
import io.github.gccammelli.pandy.studio.ui.StudioSession
import io.github.gccammelli.pandy.studio.ui.StudioTestHost
import io.github.gccammelli.pandy.ui.AppTheme
import io.github.gccammelli.pandy.ui.Nav
import io.github.gccammelli.pandy.ui.Tabs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlinx.coroutines.launch

/** The Studio tab in Pandy's bottom bar: where it shows, getting the slicer, and the print sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudioTabTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var host: StudioTestHost? = StudioTestHost()
    private var pluginInstalled = false
    private var installs = 0
    private var installError: Throwable? = null
    private var pluginVersion: String? = null
    private var latestPlugin: Result<PluginDownload> = Result.failure(ApiException("offline"))
    private var releaseReads = 0
    /** The releases updates were handed: the one Pandy checked, not another read. */
    private val updated = mutableListOf<PluginDownload>()
    /** Holds the release read or the download open until the test lets it go. */
    private var releaseGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private var downloadGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    private val platform = object : PlatformUi {
        override val appVersion = "test"
        override fun openUrl(url: String) = Unit
        override fun toast(message: String) = Unit
        override fun setDarkBars(dark: Boolean) = Unit
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Throwable?) -> Unit) = done(null)
        override fun openApp(androidPackage: String, storeUrl: String) = Unit
        override fun landscape(on: Boolean) = Unit
        override val canNotify = true
        override fun requestNotifications() = Unit
        override fun watchInBackground(on: Boolean) = Unit
        override fun pickImage(done: (ByteArray?) -> Unit) = done(null)
        override fun saveImage(jpeg: ByteArray, name: String, done: (Throwable?) -> Unit) = done(null)
        override val studio get() = host
        override fun phoneSlicerAvailable() = pluginInstalled
        override suspend fun installSlicerPlugin(progress: (Float) -> Unit) { installs++; progress(.5f); downloadGate?.await(); installError?.let { throw it } }
        override suspend fun updateSlicerPlugin(release: PluginDownload, progress: (Float) -> Unit) { updated += release; installSlicerPlugin(progress) }
        override fun slicerPluginVersion() = pluginVersion
        override suspend fun latestSlicerPlugin(): PluginDownload { releaseReads++; releaseGate?.await(); return latestPlugin.getOrThrow() }
    }

    private lateinit var st: UiState
    private var entities: Map<String, Entity> = emptyMap()
    private val printer get() = st.printers!!.single()

    @Before fun demo() {
        Repo.stop()
        val values = mutableMapOf("demo" to "true")
        Repo.init(PlatformStorage(object : KeyValue {
            override fun getString(key: String) = values[key]
            override fun putString(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
            override fun clear() = values.clear()
        }, object : SecretStore {
            private val secrets = mutableMapOf<String, String>()
            override fun get(key: String): String? = secrets[key]
            override fun set(key: String, value: String?) { if (value == null) secrets.remove(key) else secrets[key] = value }
        }, object : AppFiles {
            override fun read(name: String): ByteArray? = null
            override fun write(name: String, bytes: ByteArray) = Unit
            override fun delete(name: String) = Unit
        }))
        st = runBlocking {
            val backend = FakeHomeAssistant()
            for (field in listOf("ha", "extras")) Repo::class.java.getDeclaredField(field).apply { isAccessible = true }.set(Repo, backend)
            val infos = backend.printers()
            val states = infos.flatMap { Printer(it, emptyMap()).entityIds }.distinct().associateWith { id ->
                val e = json.parseToJsonElement(backend.get("/api/states/$id")).jsonObject
                Entity(id, e.s("state")!!, e["attributes"]!!.jsonObject)
            }
            entities = states
            UiState(on = true, printers = infos.map { Printer(it, states) }, live = true)
        }
        Repo.state.value = st
        Repo.seeModelsTip()
        StudioSession.reset(); Nav.stack.clear(); Nav.tab = 1
    }

    @After fun stop() { Repo.stop(); StudioSession.reset(); Nav.stack.clear(); Nav.tab = 1 }

    private fun show(content: @Composable () -> Unit) = compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme(content) } }

    @Test fun pandyWithoutAPhoneSlicerHasNoStudioTab() {
        host = null
        Nav.tab = STUDIO_TAB // a tab that isn't there falls back to the last one
        show { Tabs(st, printer) }
        compose.onNodeWithText("Studio").assertDoesNotExist()
        compose.onAllNodesWithText("Me").onLast().assertExists()
    }

    @Test fun theStudioTabOffersTheSlicerUntilItIsInstalledThenOpensTheEditor() {
        show { Tabs(st, printer) }
        compose.onNodeWithText("Studio").performClick()
        compose.runOnIdle { assertEquals(STUDIO_TAB, Nav.tab) }
        compose.onNodeWithText("Get the slicer").assertExists()
        compose.onNodeWithText("What are you printing?").assertDoesNotExist()
        compose.onNodeWithText(io.github.gccammelli.pandy.studio.ui.SLICER_CONSENT).assertExists()
        compose.onNodeWithText("Download and install").assertExists() // nothing is fetched until it is tapped

        installError = ApiException("The slicer isn't published yet.")
        compose.onNodeWithText("Download and install").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("The slicer isn't published yet.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Download and install").assertIsEnabled()

        installError = null
        compose.onNodeWithText("Download and install").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Install again").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("The slicer isn't published yet.").assertDoesNotExist()
        compose.onNodeWithText("Confirm the installation when Android asks. Studio opens here as soon as it is done.").assertExists()
        assertEquals(2, installs)

        pluginInstalled = true // Android finished installing it: the tab notices by itself
        compose.mainClock.advanceTimeBy(1500)
        compose.waitUntil(5000) { compose.onAllNodesWithText("What are you printing?").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Get the slicer").assertDoesNotExist()
        // The connected printer (the demo's X1 Carbon) is the one Studio starts with.
        compose.waitUntil(5000) { compose.onAllNodesWithText("X1 Carbon 0.4 nozzle").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Bambu Studio 02.08.02.61").assertExists()
        compose.onAllNodesWithText("Devices").onLast().assertExists() // the tab bar stays on Studio's first screen
    }

    /** The demo X1 Carbon, idle, with another nozzle type reported (the Bambu Lab integration's sensor state). */
    private fun withNozzle(type: String): Printer {
        fun state(key: String, value: String) = printer.info.ids.getValue(key).let { it to Entity(it, value, kotlinx.serialization.json.JsonObject(emptyMap())) }
        return Printer(printer.info, entities + state("sensor.nozzle_type", type) + state("sensor.print_status", "idle"))
    }

    /** Saves what the screen shows for the pull request, when PANDY_FLOW_EVIDENCE names a folder. */
    private fun evidence(name: String) {
        val dir = System.getenv("PANDY_FLOW_EVIDENCE") ?: return
        compose.mainClock.advanceTimeBy(500) // the sheet slides in
        compose.runOnIdle {
            // The topmost window: a sheet is a dialog of its own.
            val view = android.view.inspector.WindowInspector.getGlobalWindowViews().last()
            val bmp = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bmp))
            java.io.File(dir).apply { mkdirs() }.resolve("$name.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private val v015 = PluginDownload("https://github.com/gccammelli/pandy-slicer-plugin/releases/download/v0.1.5/pandy-slicer-plugin.apk",
        "ab".repeat(32), 92_000_000, "v0.1.5")

    @Test fun studioOffersANewerSlicerAndUpdatesItThroughTheCheckedInstaller() {
        pluginInstalled = true; pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update the slicer").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("You have 0.1.4; 0.1.5 is available.", substring = true).assertExists()
        evidence("studio-home-update")
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { installs == 1 }
        assertEquals(listOf(v015), updated, "the release that was checked is the one installed")
        compose.waitUntil(5000) { compose.onAllNodesWithText("Confirm the update when Android asks, then slice again.").fetchSemanticsNodes().isNotEmpty() }
        pluginVersion = "0.1.5" // Android installed it: the offer goes
        compose.mainClock.advanceTimeBy(1500)
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update the slicer").fetchSemanticsNodes().isEmpty() }
        assertEquals(2, releaseReads, "once when Studio opens, once more when Update slicer is tapped, none for the download")
    }

    private fun noOffer(latest: Result<PluginDownload>) {
        pluginInstalled = true; pluginVersion = "0.1.5"; latestPlugin = latest
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("What are you printing?").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithText("Update the slicer").assertDoesNotExist()
        assertEquals(1, releaseReads)
    }

    @Test fun noUpdateIsOfferedOffline() = noOffer(Result.failure(ApiException("offline")))
    @Test fun noUpdateIsOfferedForTheSameVersion() = noOffer(Result.success(v015))

    @Test fun theUpdateShowsItsProgressAndWorksWithoutKnowingTheInstalledVersion() {
        pluginVersion = null; latestPlugin = Result.success(v015)
        releaseGate = kotlinx.coroutines.CompletableDeferred(); downloadGate = kotlinx.coroutines.CompletableDeferred()
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer() }
        compose.onNodeWithText("Pandy installs the newest slicer published on GitHub. It is downloaded from GitHub", substring = true).assertExists()
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Checking…").fetchSemanticsNodes().isNotEmpty() }
        releaseGate!!.complete(Unit)
        compose.waitUntil(5000) { compose.onAllNodesWithText("Downloading… 50%").fetchSemanticsNodes().isNotEmpty() }
        downloadGate!!.complete(Unit)
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update again").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, installs)
    }

    @Test fun theCheckRunsOncePerSessionAndNotWithoutAPlatformThatCanUpdate() = runBlocking {
        val bare = object : PlatformUi {
            override val appVersion = "test"
            override fun openUrl(url: String) = Unit
            override fun toast(message: String) = Unit
            override fun setDarkBars(dark: Boolean) = Unit
            override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Throwable?) -> Unit) = done(null)
            override fun openApp(androidPackage: String, storeUrl: String) = Unit
            override fun landscape(on: Boolean) = Unit
            override val canNotify = true
            override fun requestNotifications() = Unit
            override fun watchInBackground(on: Boolean) = Unit
            override fun pickImage(done: (ByteArray?) -> Unit) = done(null)
            override fun saveImage(jpeg: ByteArray, name: String, done: (Throwable?) -> Unit) = done(null)
        }
        assertNull(bare.slicerPluginVersion())
        assertEquals("The slicer plugin is not available on this device.", kotlin.runCatching { bare.latestSlicerPlugin() }.exceptionOrNull()?.message)
        assertEquals("The slicer plugin is not available on this device.", kotlin.runCatching { bare.updateSlicerPlugin(v015) {} }.exceptionOrNull()?.message)
        pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        io.github.gccammelli.pandy.studio.ui.checkPluginUpdate(platform)
        io.github.gccammelli.pandy.studio.ui.checkPluginUpdate(platform)
        assertEquals(1, releaseReads); assertEquals(v015, StudioSession.pluginUpdate)
        StudioSession.reset(); pluginVersion = null
        io.github.gccammelli.pandy.studio.ui.checkPluginUpdate(platform)
        assertEquals(1, releaseReads, "no plugin installed: nothing to update"); assertNull(StudioSession.pluginUpdate)
    }

    @Test fun anUpdateHandedToAndroidIsReconciledWithoutReadingTheReleaseAgain() {
        StudioSession.pluginUpdate = v015; StudioSession.pluginInstalling = "v0.1.5"
        pluginVersion = null
        assertFalse(io.github.gccammelli.pandy.studio.ui.reconcilePluginUpdate(platform), "can't tell: not done")
        pluginVersion = "0.1.4"
        assertFalse(io.github.gccammelli.pandy.studio.ui.reconcilePluginUpdate(platform), "not installed yet")
        assertEquals(v015, StudioSession.pluginUpdate)
        pluginVersion = "0.1.5"
        assertTrue(io.github.gccammelli.pandy.studio.ui.reconcilePluginUpdate(platform))
        assertNull(StudioSession.pluginUpdate); assertNull(StudioSession.pluginInstalling)
        assertFalse(io.github.gccammelli.pandy.studio.ui.reconcilePluginUpdate(platform), "nothing waiting")
        assertEquals(0, releaseReads)
    }

    @Test fun aCheckCutShortIsDoneAgainNextTime() = runBlocking {
        pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        releaseGate = kotlinx.coroutines.CompletableDeferred()
        val job = launch { io.github.gccammelli.pandy.studio.ui.checkPluginUpdate(platform) }
        while (releaseReads == 0) kotlinx.coroutines.yield()
        job.cancel(); job.join()
        assertFalse(StudioSession.pluginChecked, "left Studio mid-read: not counted")
        releaseGate = null
        io.github.gccammelli.pandy.studio.ui.checkPluginUpdate(platform)
        assertTrue(StudioSession.pluginChecked); assertEquals(v015, StudioSession.pluginUpdate)
    }

    @Test fun theHomeOfferCanBeDismissedAndTheWatchStopsAfterAWhile() {
        pluginInstalled = true; pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update the slicer").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Not now").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update the slicer").fetchSemanticsNodes().isEmpty() }
        assertNull(StudioSession.pluginUpdate)
    }

    @Test fun theInstallWatchGivesUpWhenTheInstallerWasCancelledAndStartsAgainForARetry() {
        pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        val s = loadedStudio()
        s.state = FAILED
        compose.mainClock.autoAdvance = false
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer("too old", onClose = {}) }
        compose.onNodeWithText("Update slicer").performClick()
        compose.mainClock.advanceTimeBy(1000)
        compose.waitUntil(5000) { StudioSession.pluginInstalling != null }
        compose.mainClock.advanceTimeBy((io.github.gccammelli.pandy.studio.ui.INSTALL_WATCH_SECONDS + 5) * 1000L)
        assertEquals(FAILED, s.state)
        assertEquals("v0.1.5", StudioSession.pluginInstalling)
        // Update again, the same release: a new watch, which sees it once Android installs it.
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("Update again").performClick()
        compose.waitUntil(5000) { installs == 2 }
        pluginVersion = "0.1.5"
        compose.mainClock.advanceTimeBy(1500)
        compose.waitUntil(5000) { s.state == SLICE_IDLE }
        assertNull(StudioSession.pluginInstalling)
    }

    /** Studio started for the session, its profiles loaded (loading resets the slice state). */
    private fun loadedStudio(): io.github.gccammelli.pandy.studio.studio.Studio {
        val s = StudioSession.start(host!!, "Bambu Lab X1 Carbon 0.4 nozzle")
        val deadline = System.currentTimeMillis() + 10_000
        while ((s.printer == null || s.loading) && System.currentTimeMillis() < deadline) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(10)
        }
        check(s.printer != null) { "Studio didn't load: ${s.loadError}" }
        return s
    }

    private val FAILED = io.github.gccammelli.pandy.studio.studio.SliceState.Failed("too old", pluginUpdate = true)
    private val SLICE_IDLE = io.github.gccammelli.pandy.studio.studio.SliceState.Idle

    @Test fun anInstalledUpdateLeavesARunningSliceAlone() {
        pluginVersion = "0.1.5"; StudioSession.pluginInstalling = "v0.1.5"
        val s = loadedStudio()
        val running = io.github.gccammelli.pandy.studio.studio.SliceState.Running("Slicing", null)
        s.state = running
        assertTrue(io.github.gccammelli.pandy.studio.ui.reconcilePluginUpdate(platform))
        assertEquals(running, s.state)
    }

    @Test fun tappingUpdateAfterAndroidInstalledItJustClearsTheOffer() {
        pluginVersion = "0.1.4"; StudioSession.pluginUpdate = v015; StudioSession.pluginInstalling = "v0.1.5"
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer() }
        pluginVersion = "0.1.5"
        compose.onNodeWithText("Update again").performClick()
        compose.waitUntil(5000) { StudioSession.pluginInstalling == null }
        assertEquals(0, installs); assertEquals(0, releaseReads)
        assertNull(StudioSession.pluginUpdate)
    }

    @Test fun anInstallThatFinishesDuringTheRetrysReleaseReadIsNotDownloadedAgain() {
        pluginVersion = "0.1.4"; StudioSession.pluginUpdate = v015; StudioSession.pluginInstalling = "v0.1.5"
        latestPlugin = Result.success(v015); releaseGate = kotlinx.coroutines.CompletableDeferred()
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer() }
        compose.onNodeWithText("Update again").performClick()
        compose.waitUntil(5000) { releaseReads == 1 }
        pluginVersion = "0.1.5" // Android finishes while the release is read
        releaseGate!!.complete(Unit)
        compose.waitUntil(5000) { StudioSession.pluginInstalling == null }
        assertEquals(0, installs)
    }

    @Test fun aNewerReleaseReplacesTheNoNewerNotice() {
        pluginVersion = "0.1.5"; StudioSession.pluginUpdate = v015.copy(version = "v0.1.6")
        latestPlugin = Result.success(v015)
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer("too old", onClose = {}) }
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { StudioSession.notice == "No newer slicer is published yet. Try again later." }
        latestPlugin = Result.success(v015.copy(version = "v0.1.6")) // published since
        StudioSession.pluginUpdate = v015.copy(version = "v0.1.6")
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { installs == 1 }
        assertNull(StudioSession.notice)
    }

    @Test fun aStaleOfferSaysNothingNewerAfterItsCardGoes() {
        pluginInstalled = true; pluginVersion = "0.1.5"; StudioSession.pluginUpdate = v015; StudioSession.pluginChecked = true
        latestPlugin = Result.success(v015)
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update slicer").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update the slicer").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("No newer slicer is published yet. Try again later.").assertExists()
    }

    @Test fun anUpdateInstalledWhileStudioWasAwayClearsItsOfferAndTheFailureItWasFor() {
        pluginInstalled = true; pluginVersion = "0.1.5"; latestPlugin = Result.success(v015)
        StudioSession.pluginUpdate = v015; StudioSession.pluginInstalling = "v0.1.5"
        val s = StudioSession.start(host!!, "Bambu Lab X1 Carbon 0.4 nozzle")
        s.state = io.github.gccammelli.pandy.studio.studio.SliceState.Failed("too old", pluginUpdate = true)
        Nav.tab = STUDIO_TAB
        show { Tabs(st, printer) }
        compose.waitUntil(5000) { s.state == io.github.gccammelli.pandy.studio.studio.SliceState.Idle }
        assertNull(StudioSession.pluginUpdate); assertNull(StudioSession.pluginInstalling)
    }

    @Test fun anUpdateFromTheFailedSliceClearsTheFailureOnceInstalled() {
        pluginVersion = "0.1.4"; latestPlugin = Result.success(v015)
        val s = loadedStudio()
        s.state = FAILED
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer("too old", onClose = {}) }
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update again").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(FAILED, s.state, "Android hasn't installed it yet (or the user cancelled): the offer stays")
        pluginVersion = "0.1.5"
        compose.mainClock.advanceTimeBy(1500)
        compose.waitUntil(5000) { s.state == SLICE_IDLE }
    }

    @Test fun aSliceThePluginIsTooOldForOffersTheUpdateRightThere() {
        pluginVersion = "0.1.4"; StudioSession.pluginUpdate = v015
        var closed = 0
        show { io.github.gccammelli.pandy.studio.ui.UpdateSlicer("Your printer has High Flow nozzles, and this version of the Pandy slicer " +
            "plugin only slices for Standard ones. Update the Pandy slicer plugin and slice again.", onClose = { closed++ }) }
        compose.onNodeWithText("You have 0.1.4; 0.1.5 is available.", substring = true).assertExists()
        evidence("plate-too-old-update")
        // Nothing newer published yet: the same plugin isn't downloaded again.
        latestPlugin = Result.success(v015.copy(version = "v0.1.4"))
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("No newer slicer is published yet. Try again later.").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, installs)
        assertNull(StudioSession.pluginUpdate, "the stale offer goes")
        latestPlugin = Result.success(v015)
        installError = ApiException("The slicer download doesn't match the published file; not installing it.")
        compose.onNodeWithText("Update slicer").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("The slicer download doesn't match the published file; not installing it.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Update slicer").assertExists() // nothing installed: try again
        compose.onNodeWithText("Not now").performClick()
        assertEquals(1, closed)
    }

    @Test fun thePrintSheetSaysWhichNozzlesThePlateIsFor() {
        // The real sheet, which checks the printer. Repo keeps the storage of whichever test started it first.
        val store = Repo::class.java.getDeclaredField("store").apply { isAccessible = true }.get(Repo) as PlatformStorage
        val demo = store.settings.getString("demo")
        store.settings.putString("demo", null)
        try {
            val hf = withNozzle("high_flow_hardened_steel")
            val pla = listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#00AE42"))
            Nav.tab = STUDIO_TAB
            val forHighFlow = StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", pla, listOf("High Flow"))
            var print by androidx.compose.runtime.mutableStateOf(forHighFlow)
            show { StudioPrintSheet(print, hf) {} }
            compose.onNodeWithText("${hf.name} · X1 Carbon 0.4 nozzle · High Flow").assertExists()
            compose.onNodeWithText("This plate was sliced", substring = true).assertDoesNotExist()
            evidence("print-sheet-high-flow")
            // A plate sliced for Standard nozzles (before Pandy knew about them) is not sent to a High Flow one: the printer would refuse it.
            print = StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", pla)
            compose.onNodeWithText("${hf.name} · X1 Carbon 0.4 nozzle").assertExists()
            compose.onNodeWithText("This plate was sliced for Standard nozzles, and ${hf.name} has High Flow nozzles. Slice it again in Studio.").assertExists()
            evidence("print-sheet-standard-plate-on-high-flow")
        } finally { store.settings.putString("demo", demo) }
    }

    @Test fun studioShowsTheConnectedPrintersHighFlowNozzle() {
        pluginInstalled = true
        val hf = withNozzle("high_flow_hardened_steel")
        Nav.tab = STUDIO_TAB
        show { Tabs(st.copy(printers = listOf(hf)), hf) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("X1 Carbon 0.4 nozzle · HF").fetchSemanticsNodes().isNotEmpty() }
        evidence("studio-home-high-flow")
    }

    @Test fun printingAStudioPlateAsksBeforeItStarts() {
        var closed = 0
        val print = StudioPrint(byteArrayOf(1), "Cube.gcode.3mf", "Bambu Lab X1 Carbon 0.4 nozzle", listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#00AE42")))
        Nav.tab = STUDIO_TAB
        show { StudioPrintSheet(print, printer) { closed++ } }
        compose.onNodeWithText("Cube").assertExists()
        compose.onNodeWithText("${printer.name} · X1 Carbon 0.4 nozzle").assertExists()
        compose.onNodeWithText("1 · PLA").assertExists()
        // The filament row opens the loaded spools; the chosen one is shown on the row.
        val auto = studioTrays(print, printer).single()
        val other = printer.loadedSpools().first { it.first != auto }.first
        compose.onNodeWithText("1 · PLA").performClick()
        compose.onNodeWithText("Please select filament").assertExists()
        compose.onNodeWithText(trayLabel(other)).performClick()
        compose.onNodeWithText("Please select filament").assertDoesNotExist()
        compose.onNodeWithText(trayLabel(other)).assertExists()
        compose.onNodeWithText("Start demo print?").assertDoesNotExist()
        compose.onNodeWithText("Print (demo)").performClick()
        compose.onNodeWithText("Start demo print?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Start demo print?").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, closed); assertEquals(STUDIO_TAB, Nav.tab) }

        compose.onNodeWithText("Print (demo)").performClick()
        compose.onNodeWithText("Start").performClick()
        compose.runOnIdle { assertEquals(1, closed); assertEquals(1, Nav.tab); assertNull(StudioSession.print) }
    }
}
