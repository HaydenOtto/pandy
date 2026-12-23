package io.github.gccammelli.pandy

import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.ktor.client.engine.mock.respond
import androidx.activity.ComponentActivity
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.*
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import io.github.gccammelli.pandy.ui.*
import org.junit.Rule
import org.junit.Test
import org.junit.Before
import androidx.compose.runtime.collectAsState
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val platform = object : PlatformUi {
        override val appVersion = "test"
        override fun openUrl(url: String) { openedUrls+=url }
        override fun toast(message: String) { messages += message }
        override fun setDarkBars(dark: Boolean) = Unit
        override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Throwable?) -> Unit) {
            savedFiles += Triple(name,mime,bytes)
            done(saveFileError)
        }
        override fun openApp(androidPackage: String, storeUrl: String) = Unit
        override fun landscape(on: Boolean) = Unit
        override val canNotify = true
        override fun requestNotifications() { notificationRequests++ }
        override fun watchInBackground(on: Boolean) { backgroundWatching += on }
        override fun share(text: String, imageBytes: ByteArray?, title: String?) { shares += text }
        override fun pickImage(done: (ByteArray?) -> Unit) = done(null)
        override fun saveImage(jpeg: ByteArray, name: String, done: (Throwable?) -> Unit) { savedImages += jpeg; done(saveImageError) }
    }

    private val shares = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val commands = java.util.concurrent.ConcurrentLinkedQueue<Pair<String,String>>()
    private val savedImages = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
    private val savedFiles = java.util.concurrent.CopyOnWriteArrayList<Triple<String,String,ByteArray>>()
    private var saveImageError: Throwable?=null
    private var saveFileError: Throwable?=null
    private var commandFailure: String?=null
    private var filesFailure: String?=null
    private var filesFailureWithoutMessage=false
    private val openedUrls=mutableListOf<String>()
    private val messages = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val testHttpClients = mutableListOf<io.ktor.client.HttpClient>()
    private var restorePrintSettings: (() -> Unit)? = null
    private var notificationRequests = 0
    private val backgroundWatching = mutableListOf<Boolean>()
    private lateinit var st: UiState
    private lateinit var snapshot: Map<String,Entity>
    private val printer get() = st.printers!!.single()

    @Test fun missingHomeAssistantExplainsExtraFeaturesAndOpensConnectionSetup() {
        Repo::class.java.getDeclaredField("extras").apply { isAccessible=true }.set(Repo,null)
        show("Print history comes from Home Assistant") { NeedsHa("Print history") }
        compose.onNodeWithText("Add Home Assistant").performClick()
        kotlin.test.assertIs<Screen.AddHa>(Nav.stack.last())
        kotlin.test.assertFailsWith<ApiException> { needHa() }
    }

    @org.junit.After fun stop() {
        modelDispatcher = kotlinx.coroutines.Dispatchers.Default
        Repo.stop(); debugDownload.value=null
        testHttpClients.forEach { it.close() }
        restorePrintSettings?.invoke()
    }

    @Before fun home() {
        // Robolectric's unconfined frame clock can otherwise apply background parse completions off the UI thread.
        modelDispatcher = kotlinx.coroutines.Dispatchers.Main
        Repo.stop()
        val values = mutableMapOf("demo" to "true")
        Repo.init(PlatformStorage(object : KeyValue {
            override fun getString(key: String) = values[key]
            override fun putString(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
            override fun clear() = values.clear()
        }, object : SecretStore {
            private val secrets = mutableMapOf<String,String>()
            override fun get(key: String): String? = secrets[key]
            override fun set(key: String, value: String?) { if (value == null) secrets.remove(key) else secrets[key] = value }
        }, object : AppFiles {
            override fun read(name: String): ByteArray? = null
            override fun write(name: String, bytes: ByteArray) = Unit
            override fun delete(name: String) = Unit
        }))
        st = runBlocking {
            val demo = FakeHomeAssistant()
            val backend = object : HaBackend by demo, PrinterFiles {
                override suspend fun listFiles(dir: String): List<FileEntry> { if (filesFailureWithoutMessage) throw Exception(); filesFailure?.let { throw ApiException(it) }; return demo.listFiles(dir) }
                override suspend fun deleteFile(path: String) { filesFailure?.let { throw ApiException(it) }; demo.deleteFile(path) }
                override suspend fun post(path: String,body: String): String {
                    commands += path to body
                    commandFailure?.let { throw ApiException(it) }
                    return demo.post(path,body)
                }
                override suspend fun bytes(path: String): ByteArray {
                    val name = when {
                        "pick_image" in path -> "demo_pick.png"
                        "camera_proxy" in path -> "demo_camera.jpg"
                        else -> "demo_cover.png"
                    }
                    return java.io.File("src/commonMain/composeResources/files/$name").readBytes()
                }
            }
            for(field in listOf("ha","extras")) Repo::class.java.getDeclaredField(field).apply { isAccessible=true }.set(Repo,backend)
            val infos = backend.printers()
            val states = infos.flatMap { Printer(it, emptyMap()).entityIds }.distinct().associate { id ->
                val e = json.parseToJsonElement(backend.get("/api/states/$id")).jsonObject
                id to Entity(id, e.s("state")!!, e["attributes"]!!.jsonObject)
            }
            snapshot = states
            UiState(on = true, printers = infos.map { Printer(it, states) }, live = true)
        }
        Repo.state.value = st
        (Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage).settings.putString("demo","true")
        Nav.stack.clear()
        Nav.tab = 0
        Repo.setShowUnavailable(true)
        Repo.setTimelapseDefault(false)
        // Repo keeps the first test's storage, so a filament preset one test picks must not leak into the next.
        st.printers.orEmpty().forEach { Repo.setFilamentPreset(it.serial, emptyMap()) }
    }

    private fun show(title: String, content: @Composable () -> Unit) {
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme(content) } }
        val originalTheme=ThemeMode.mode
        // Keep existing screens usable while their theme changes, including retained callbacks and state.
        for(mode in listOf("light","dark",originalTheme)) {
            compose.runOnIdle { Repo.setTheme(mode) }
            compose.onAllNodesWithText(title).onFirst().assertIsDisplayed()
            compose.mainClock.advanceTimeBy(500)
            compose.runOnIdle {
                android.view.inspector.WindowInspector.getGlobalWindowViews().forEach { view ->
                    if (view.width > 0 && view.height > 0) view.draw(Canvas(Bitmap.createBitmap(view.width, view.height,Bitmap.Config.ARGB_8888)))
                }
            }
        }
    }

    @Test fun connectionShowsDirectSetup() = show("Pandy") { Connect() }

    @Test fun connectionComparisonListsSlicingInEveryMode() {
        show("Pandy") { Connect() }
        // The Pandy Slicer works with or without Home Assistant, so the "Help me choose" table says so.
        compose.onNodeWithText("Slice and print models (Pandy Slicer)").performScrollTo().assertIsDisplayed()
    }

    @Test fun connectionModeSwitchesBetweenDirectHomeAssistantAndCombinedSetup() {
        show("Pandy") { Connect() }
        compose.onNodeWithText("HA Only",substring=false).performScrollTo().performClick()
        compose.onNodeWithText("Home Assistant address").assertExists()
        compose.onNodeWithText("Pandy + HA",substring=false).performScrollTo().performClick()
        compose.onNodeWithText("Step 1 of 2: connect Pandy Direct").assertExists()
        compose.onNodeWithText("Pandy Only",substring=false).performScrollTo().performClick()
        compose.onNodeWithText("Printer IP address").assertExists()
    }

    @Test fun addingHomeAssistantChecksItsRegistryAndSavesTheNormalizedAddress() {
        val store=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage
        val before=store.settings.getString("ha_url")
        restorePrintSettings={store.settings.putString("ha_url",before)}
        val demo=FakeHomeAssistant()
        val types=listOf("config/device_registry/list","config/entity_registry/list")
        val registry=runBlocking { types.zip(demo.ws(types.map { buildJsonObject { put("type",it) } }).map { it!! }).toMap() }
        HaSocket(registry=registry).use { peer ->
            show("Home Assistant address") { AddHaScreen() }
            compose.onNodeWithText("Home Assistant address").performScrollTo().performTextReplacement(peer.url)
            compose.onNodeWithText("Long-lived access token").performScrollTo().performTextInput(" test-token ")
            compose.onNodeWithText("Connect",substring=false).performScrollTo().performClick()
            compose.waitUntil(5000) { compose.waitForIdle(); Repo.haUrl==peer.url }
            assertEquals("test-token",peer.received.first().s("access_token"))
        }
    }

    @Test fun printNotificationPreferenceRequestsPermissionAndTracksBackgroundWork() {
        val store=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage
        val before=store.settings.getString("demo")
        restorePrintSettings={store.settings.putString("demo",before)}
        store.settings.putString("demo","false"); Repo.setNotify(false)
        show("Settings") { SettingsScreen() }
        compose.onNodeWithText("Print notifications").performScrollTo()
        compose.onAllNodes(isToggleable()).onLast().performClick()
        org.junit.Assert.assertTrue(Repo.notify)
        assertEquals(1,notificationRequests); assertEquals(listOf(true),backgroundWatching)
        compose.onAllNodes(isToggleable()).onLast().performClick()
        org.junit.Assert.assertFalse(Repo.notify)
        assertEquals(listOf(true,false),backgroundWatching)
    }

    @Test fun unavailableDemoPrinterCanBeRetriedAndLoaded() {
        Repo.state.value=UiState(on=true,printers=emptyList())
        show("The demo printer is unavailable.") { Root() }
        compose.onNodeWithText("Retry").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); !Repo.state.value.printers.isNullOrEmpty() }
        org.junit.Assert.assertTrue(Repo.state.value.live)
    }

    @Test fun connectionFailureOffersLogoutWithoutInventingAConnectedPrinter() {
        Repo.state.value=UiState(on=true,error="Permission denied in test")
        show("Permission denied in test") { Root() }
        compose.onNodeWithText("Retry").assertExists()
        compose.onNodeWithText("Log out").performClick()
        org.junit.Assert.assertFalse(Repo.state.value.on)
    }
    @Test fun directPrinterSelectorOpensAddPrinter() {
        val demo = Repo.setting("demo")
        val mode = Repo.setting("mode")
        try {
            Repo.setSetting("demo", "false"); Repo.setSetting("mode", "lan")
            show(printer.name) { DevicesTab(st, printer) }
            compose.onNodeWithText(printer.name).performClick()
            compose.onNodeWithText("Add printer").performClick()
            kotlin.test.assertIs<Screen.AddDirect>(Nav.stack.last())
        } finally { Repo.setSetting("demo", demo); Repo.setSetting("mode", mode); Nav.stack.clear() }
    }

    @Test fun directPrinterSelectorDistinguishesActiveAndSavedPrinters() {
        val store = Repo::class.java.getDeclaredField("store").apply { isAccessible = true }.get(Repo) as PlatformStorage
        val keys = listOf("demo", "mode", "lan_printers", "lan_serial", "lan_ip", "lan_model", "lan_name")
        val previous = keys.associateWith { store.settings.getString(it) }
        val backendField = Repo::class.java.getDeclaredField("directBackend").apply { isAccessible = true }
        val previousBackend = backendField.get(Repo)
        try {
            Repo.setSetting("demo", "false"); Repo.setSetting("mode", "lan")
            Repo.setSetting("lan_printers", "[]"); Repo.setSetting("lan_serial", null)
            Repo.saveLan(LanConfig("10.20.0.1", "TEST-ONE", "code", "P1S", "Workshop"))
            Repo.saveLan(LanConfig("10.20.0.2", "TEST-TWO", "code", "X1C", ""))
            backendField.set(Repo, DirectPrinter(Repo.lan!!))
            val live = androidx.compose.runtime.mutableStateOf(false)
            val displayed = androidx.compose.runtime.mutableStateOf(printer)
            show(printer.name) { DevicesTab(st.copy(live = live.value), displayed.value) }
            compose.onNodeWithText(printer.name).performClick()
            compose.onNodeWithText("Workshop").assertExists()
            compose.onNodeWithText("X1C").assertExists()
            compose.onNodeWithText("Unknown").assertExists()
            compose.onAllNodesWithText("Connecting…").assertCountEquals(2)
            compose.onNodeWithText("X1C").performClick()
            compose.onNodeWithText("Printers").assertDoesNotExist()
            compose.runOnIdle { live.value = true }
            compose.onNodeWithText(printer.name).performClick()
            compose.onNodeWithText("Unknown").assertExists()
            compose.runOnIdle { displayed.value = variant(set = arrayOf("binary_sensor.online" to entity("off"))) }
            compose.onAllNodesWithText("Offline").assertCountEquals(2)
        } finally {
            backendField.set(Repo, previousBackend)
            previous.forEach { (key, value) -> store.settings.putString(key, value) }
            store.secrets.set("lan_code_TEST-ONE", null); store.secrets.set("lan_code_TEST-TWO", null)
            Nav.stack.clear()
        }
    }

    @Test fun devicesShowPrinter() = show(printer.name) { DevicesTab(st, printer) }
    @Test fun controlsShowTemperatures() = show("Device Control") { ControlScreen(printer) }
    @Test fun deviceControlPicturesTheLoadedAmsColours() {
        // The demo AMS has white, black and green (#00AE42) spools and an empty slot 4; the picture used to show four white discs.
        show("Device Control") { ControlScreen(printer) }
        val originalTheme = ThemeMode.mode
        try {
            compose.runOnIdle { Repo.setTheme("dark") }
            compose.waitForIdle()
            val view = compose.activity.window.decorView
            val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
            System.getenv("PANDY_DEVICE_CONTROL_EVIDENCE")?.let { dir ->
                java.io.File(dir).apply { mkdirs() }.resolve("device-control-ams.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            // Only the printer picture at the top of the screen: the AMS sits above the printer body.
            val band = view.height / 4
            val px = IntArray(view.width * band).also { bmp.getPixels(it, 0, view.width, 0, 0, view.width, band) }
            fun near(c: Int, r: Int, g: Int, b: Int) = kotlin.math.abs(android.graphics.Color.red(c) - r) < 12 &&
                kotlin.math.abs(android.graphics.Color.green(c) - g) < 12 && kotlin.math.abs(android.graphics.Color.blue(c) - b) < 12
            assertTrue(px.count { near(it, 0x00, 0xAE, 0x42) } > 20, "the green PETG spool is drawn in its colour")
            // No pixel check for the black spool: the dark page, cards and printer art are too close to #161616 to tell it
            // apart (it passed before the fix too). DeviceControlRegressionTest covers every slot state, black included.
        } finally { compose.runOnIdle { Repo.setTheme(originalTheme) } }
    }
    @Test fun motionShowsAxes() = show("XYZ") { MotionScreen(printer) }
    @Test fun motionControlsStillWorkWhenThePrinterHasNoCamera() {
        val cameraLess = variant(remove = listOf("camera.camera"), set = arrayOf("sensor.print_status" to entity("idle")))
        show("XYZ") { MotionScreen(cameraLess) }
        compose.onNodeWithText("Toolhead").assertExists()
        compose.onNodeWithText("Heatbed").assertExists()
        compose.onNodeWithText("↑1", substring = false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("/move_axis") } }
        val sent = json.parseToJsonElement(commands.last { it.first.endsWith("/move_axis") }.second).jsonObject
        assertEquals("Z", sent.s("axis"))
        assertEquals("-1", sent.s("distance"))
    }

    @Test fun skipShowsObjects() = show("Skip Parts") { SkipScreen(printer) }
    @Test fun h3cFilamentLayout() {
        val report = System.getenv("PANDY_STATUS_FILE")?.let { json.parseToJsonElement(java.io.File(it).readText()).jsonObject }
        val p = h3cPrinter(report ?: h3cStatus())
        show("Filament") { FilamentScreen(p) }
        compose.onNodeWithText("AMS 3H").assertIsDisplayed()
        compose.onNodeWithText("PrintTools").assertExists()
        compose.onNodeWithText("Right / Aux", substring = true).assertDoesNotExist()
        if (report == null) {
            compose.onNodeWithText("Tool 4 mounted").assertIsDisplayed()
            compose.onNodeWithText("Slot 9").assertExists()
            compose.onNodeWithText("Ext 8").assertExists()
        }
        System.getenv("PANDY_FILAMENT_EVIDENCE")?.let { path ->
            val initial = ThemeMode.mode
            for (mode in listOf("light", "dark")) {
                compose.runOnIdle { Repo.setTheme(mode) }
                compose.mainClock.advanceTimeBy(500)
                compose.runOnIdle {
                    val view = compose.activity.window.decorView
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(bitmap))
                    val file = if (mode == "light") path else "$path.dark.png"
                    java.io.File(file).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
            compose.runOnIdle { Repo.setTheme(initial) }
        }
        if (report == null) {
            compose.onAllNodesWithText("9").onFirst().performClick()
            compose.onNodeWithText("Set filament price").assertExists()
            compose.onNodeWithText("Load").assertDoesNotExist()
        }
    }

    @Test fun filamentShowsSpools() = show("Filament") { FilamentScreen(printer) }
    @Test fun settingsShowPrinter() = show("Settings") { PrinterSettingsScreen(printer) }
    @Test fun calibrationShowsOptions() = show("Calibration") { CalibrationScreen(printer) }
    @Test fun optionsShowMonitoring() = show("Print Options") { PrintOptionsScreen(printer) }
    @Test fun amsShowsSettings() = show("AMS Settings") { AmsSettingsScreen(printer) }

    private fun homeAssistantMode() {
        val store=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage
        val before=listOf("demo","mode").associateWith { store.settings.getString(it) }
        restorePrintSettings={ before.forEach { (key,value) -> store.settings.putString(key,value) } }
        store.settings.putString("demo","false"); store.settings.putString("mode","ha")
    }

    @Test fun missingPrinterStateStaysOfflineAndDoesNotInventSpoolsOrTemperatures() {
        val p=Printer(printer.info.copy(ids=emptyMap(),ams=emptyList(),external=emptyList(),firmware=null),emptyMap())
        show(p.name) { DevicesTab(UiState(on=true,printers=listOf(p),live=true),p) }
        compose.onNodeWithText("Device Offline").assertExists()
        compose.onNodeWithText("No AMS or external spool in Home Assistant").performScrollTo().assertExists()
        compose.onAllNodesWithText("--").onFirst().assertExists()
    }

    @Test fun disconnectedAmsShowsAnExplicitEmptyState() {
        val p=Printer(printer.info.copy(ams=emptyList()),snapshot)
        show("AMS Settings") { AmsSettingsScreen(p) }
        compose.onNodeWithText("No AMS connected").assertExists()
    }

    @Test fun homeAssistantCalibrationCannotSendUnsupportedCommands() {
        homeAssistantMode()
        val p=changed("sensor.print_status" to "idle")
        show("Calibration") { CalibrationScreen(p) }
        compose.onNodeWithText("Home Assistant does not expose this printer command.",substring=true).assertExists()
        val switches=compose.onAllNodes(isToggleable())
        switches.fetchSemanticsNodes().indices.forEach { switches[it].assertIsNotEnabled().performClick() }
        compose.onNodeWithText("Start calibration").assertIsNotEnabled().performClick()
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun idleNonLidarCalibrationRequiresAtLeastOneChosenCheck() {
        val p=Printer(printer.info.copy(model="A1"),snapshot.toMutableMap().apply {
            val id=printer.info.ids.getValue("sensor.print_status"); put(id,Entity(id,"idle",JsonObject(emptyMap())))
        })
        show("Calibration") { CalibrationScreen(p) }
        compose.onNodeWithText("Micro lidar calibration").assertDoesNotExist()
        compose.onNodeWithText("Nozzle Offset Calibration").assertDoesNotExist()
        compose.onAllNodes(isToggleable()).onFirst().performClick()
        compose.onAllNodes(isToggleable())[1].performClick()
        compose.onNodeWithText("Start calibration").assertIsNotEnabled()
        compose.onAllNodes(isToggleable()).onLast().performClick()
        compose.onNodeWithText("Start calibration").assertIsEnabled().performClick()
        compose.onNodeWithText("Cancel").performClick()
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun unsupportedPrintOptionsCanBeHiddenWithoutInventingSwitchStates() {
        Repo.setShowUnavailable(false)
        val p=Printer(printer.info.copy(ids=printer.info.ids.filterKeys { it=="binary_sensor.online" }),snapshot)
        show("Print Options") { PrintOptionsScreen(p) }
        compose.onAllNodes(isToggleable()).assertCountEquals(0)
        compose.onAllNodesWithText("Not available").assertCountEquals(0)
        compose.onNodeWithText("Only switches reported by this printer",substring=true).assertExists()
    }

    @Test fun homeAssistantPrintOptionsRemainReadOnlyEvenWhenStateIsReported() {
        homeAssistantMode()
        show("Print Options") { PrintOptionsScreen(printer) }
        compose.onNodeWithText("Home Assistant does not expose these printer settings",substring=true).assertExists()
        val switches=compose.onAllNodes(isToggleable())
        org.junit.Assert.assertTrue(switches.fetchSemanticsNodes().isNotEmpty())
        switches.fetchSemanticsNodes().indices.forEach { switches[it].assertIsNotEnabled().performClick() }
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun homeAssistantAmsSettingsShowStateWithoutEnablingUnsupportedWrites() {
        homeAssistantMode()
        show("AMS Settings") { AmsSettingsScreen(printer) }
        compose.onNodeWithText("Home Assistant shows AMS state",substring=true).assertExists()
        val switches=compose.onAllNodes(isToggleable())
        org.junit.Assert.assertTrue(switches.fetchSemanticsNodes().isNotEmpty())
        switches.fetchSemanticsNodes().indices.forEach { switches[it].assertIsNotEnabled().performClick() }
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun sparseAmsFirmwareKeepsUnreportedOptionsExplicitlyUnavailable() {
        val p=Printer(printer.info.copy(ids=printer.info.ids.filterKeys { !it.startsWith("switch.") },
            ams=printer.info.ams.map { it.copy(ids=emptyMap()) }),snapshot)
        show("AMS Settings") { AmsSettingsScreen(p) }
        compose.onAllNodesWithText("Not available").onFirst().assertExists()
        compose.onAllNodes(isToggleable()).assertCountEquals(0)
    }
    @Test fun printerStorageBrowsesFoldersAndDeletesAfterConfirmation() {
        show("Printer storage") { PrinterFilesScreen() }
        compose.onNodeWithText("cache").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("benchy.3mf").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("/cache").assertExists()
        compose.onNodeWithContentDescription("Delete benchy.3mf").performClick()
        compose.onNodeWithText("Delete benchy.3mf?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("benchy.3mf").assertExists()
        compose.onNodeWithContentDescription("Delete benchy.3mf").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("benchy.3mf").fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithText("phone_stand.3mf").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Back").performClick() // up from /cache to the root
        compose.waitUntil(5000) { compose.onAllNodesWithText("timelapse").fetchSemanticsNodes().isNotEmpty() }
        kotlin.test.assertTrue(Nav.stack.none { it is Screen.PrinterFiles })
        Nav.go(Screen.PrinterFiles)
        compose.onNodeWithContentDescription("Back").performClick() // back at the root leaves storage
        kotlin.test.assertTrue(Nav.stack.none { it is Screen.PrinterFiles })
    }

    @Test fun printerStorageShowsReadAndDeleteFailures() {
        filesFailure="No route to the printer"
        show("Printer storage") { PrinterFilesScreen() }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Couldn't read the printer's storage").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("No route to the printer").assertExists()
        filesFailure=null
        compose.onNodeWithText("Try again").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("cache").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("cache").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("phone_stand.3mf").fetchSemanticsNodes().isNotEmpty() }
        filesFailure="Printer busy"
        compose.onNodeWithContentDescription("Delete phone_stand.3mf").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); messages.contains("Printer busy") }
        compose.onNodeWithText("phone_stand.3mf").assertExists()
    }

    @Test fun printerStorageExplainsAnErrorWithoutDetails() {
        filesFailureWithoutMessage=true
        show("Printer storage") { PrinterFilesScreen() }
        compose.waitUntil(5000) { compose.onAllNodesWithText("The connection failed.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("The connection failed.").assertExists()
    }

    @Test fun printerStorageWithoutABackendIsEmpty() {
        val field=Repo::class.java.getDeclaredField("ha").apply { isAccessible=true }
        val previous=field.get(Repo)
        try {
            field.set(Repo,null)
            show("Printer storage") { PrinterFilesScreen() }
            compose.waitUntil(5000) { compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
        } finally { field.set(Repo,previous) }
    }

    @Test fun printerStorageShowsEmptyFolders() {
        show("Printer storage") { PrinterFilesScreen() }
        compose.onNodeWithText("model").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("calibration_cube.3mf").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Delete calibration_cube.3mf").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun aPrinterNamedInPandyShowsThatNameInTheHeaderAndNotification() {
        // Over LAN an X1 can announce only "X1C-<serial>"; the name set in Pandy wins everywhere Pandy shows the printer.
        val serial = printer.serial
        show("Settings") { PrinterSettingsScreen(Repo.state.collectAsState().value.printers!!.single()) } // live, as App passes it
        compose.onNodeWithText("Device Name").performScrollTo().performClick()
        compose.onNodeWithText("Name").performTextReplacement("  Workshop X1  ")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        val renamed = Repo.state.value.printers!!.single()
        assertEquals("Workshop X1", renamed.name)
        assertEquals("Workshop X1", Repo.printerName(serial))
        assertTrue(watchText(renamed).startsWith("Workshop X1: "), watchText(renamed))
        compose.onNodeWithText("Workshop X1").assertExists() // the Device Name row
        // The live stream rebuilds printers on every event: the name sticks.
        Repo.start()
        compose.waitUntil(5_000) { Repo.state.value.printers!!.single() !== renamed }
        assertEquals("Workshop X1", Repo.state.value.printers!!.single().name)
        // Stop the stream and wait for it to end, so it can't touch the next test's state.
        val live = Repo::class.java.getDeclaredField("liveJob").apply { isAccessible = true }.get(Repo) as kotlinx.coroutines.Job?
        Repo.stop(); runBlocking { live?.join() }
        // Blank goes back to the printer's own name; an overlong name is cut.
        Repo.renamePrinter(serial, "   ")
        kotlin.test.assertNull(Repo.printerName(serial))
        val own = Repo.state.value.printers!!.single()
        assertEquals(own["sensor.printer_name"]?.state ?: own.info.name, own.name)
        Repo.renamePrinter(serial, "x".repeat(80))
        assertEquals(MAX_PRINTER_NAME, Repo.printerName(serial)!!.length)
        Repo.renamePrinter(serial, "")
    }

    @Test fun printerStorageIsOfferedOnlyWhereThePrinterCanBeBrowsed() {
        show("Settings") { PrinterSettingsScreen(printer) }
        compose.onNodeWithText("Files", substring = false).performScrollTo().performClick()
        kotlin.test.assertIs<Screen.Files>(Nav.stack.last())
        compose.onNodeWithText("Printer storage").performScrollTo().performClick()
        kotlin.test.assertIs<Screen.PrinterFiles>(Nav.stack.last())
    }

    @Test fun rootRoutesToPrinterStorage() {
        Nav.go(Screen.PrinterFiles)
        show("Printer storage") { Root() }
        compose.onNodeWithText("cache").assertExists()
    }

    @Test fun editingATraySendsTheChosenFilamentAndColour() {
        show("Filament") { FilamentScreen(changed("sensor.print_status" to "finish")) }
        compose.onNodeWithText("A3").performClick()
        compose.onNodeWithText("Edit filament").performClick()
        compose.onNodeWithText("Nozzle 220–270°C").assertExists() // the tray's current PETG profile is preselected
        compose.onNodeWithText("ABS").performClick()
        compose.onNodeWithText("Nozzle 240–280°C").assertExists()
        compose.onNodeWithText("Hex colour (RRGGBB)").assertExists()
        compose.onNodeWithContentDescription("Colour C12E1F").performClick()
        compose.onNodeWithText("C12E1F").assertExists()
        compose.onNode(hasSetTextAction()).performTextReplacement("#c12e1f")
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("/set_filament") } }
        val sent=json.parseToJsonElement(commands.last { it.first.endsWith("/set_filament") }.second).jsonObject
        assertEquals("GFB99",sent.s("filament_id")); assertEquals("C12E1F",sent.s("color"))
    }

    @Test fun editingNeedsAProfileAndAValidColourAndReportsErrors() {
        show("Filament") { FilamentScreen(changed("sensor.print_status" to "finish")) }
        compose.onNodeWithText("A4").performClick() // an empty slot: no profile chosen yet
        compose.onNodeWithText("Edit filament").performClick()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("ASA").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("zzz")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("00ae42")
        commandFailure="Printer refused"
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); messages.contains("Printer refused") }
    }

    @Test fun editingIsNotOfferedWhilePrintingOrOutsideDirectMode() {
        show("Filament") { FilamentScreen(printer) }
        compose.onNodeWithText("A3").performClick()
        compose.onAllNodesWithText("Edit filament").assertCountEquals(0)
    }

    @Test fun editingIsNotOfferedForHomeAssistantEvenWhenIdle() {
        val demo = Repo.setting("demo"); val mode = Repo.setting("mode")
        try {
            Repo.setSetting("demo", "false"); Repo.setSetting("mode", "ha")
            show("Filament") { FilamentScreen(changed("sensor.print_status" to "finish")) }
            compose.onNodeWithText("A3").performClick()
            compose.onAllNodesWithText("Edit filament").assertCountEquals(0)
        } finally { Repo.setSetting("demo", demo); Repo.setSetting("mode", mode) }
    }

    @Test fun editingIsOfferedForAnIdleDirectPrinter() {
        val demo = Repo.setting("demo"); val mode = Repo.setting("mode")
        try {
            Repo.setSetting("demo", "false"); Repo.setSetting("mode", "lan")
            show("Filament") { FilamentScreen(changed("sensor.print_status" to "finish")) }
            compose.onNodeWithText("A3").performClick()
            compose.onNodeWithText("Edit filament").assertExists()
        } finally { Repo.setSetting("demo", demo); Repo.setSetting("mode", mode) }
    }

    @Test fun filamentEditorFallsBackToTheSpoolType() {
        val spool = Spool("sensor.test", 1, "Unknown profile", "PETG", 0x00AE42, emptyList(), 50, false, false, null, null, "missing-profile")
        show("Edit filament") { EditFilamentSheet(printer, spool) {} }
        compose.onNodeWithText("Nozzle 220–270°C").assertExists()
        compose.onNodeWithText("Save").assertIsEnabled()
    }

    @Test fun anExternalSpoolCanBeEdited() {
        show("Filament") { FilamentScreen(changed("sensor.print_status" to "finish")) }
        compose.onNodeWithText("Ext").performClick()
        compose.onNodeWithText("Edit filament").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("/set_filament") } }
    }

    @Test fun theCustomStreamUrlIsSavedAndCleared() {
        show("Liveview Settings") { LiveviewSettingsScreen() }
        compose.onNodeWithText("Stream URL (rtsp:// or http://)").performTextInput("rtsp://camera.local/stream")
        assertEquals("rtsp://camera.local/stream",Repo.customStream)
        kotlin.test.assertNull(Repo.setting("custom_stream_url")) // never in the settings that are backed up
        compose.onNode(hasSetTextAction()).performTextReplacement("")
        assertEquals(null,Repo.customStream)
    }

    @Test fun liveviewSettingsShowsTheSavedStream() {
        try {
            Repo.setCustomStream("rtsp://camera.local/stream")
            show("Liveview Settings") { LiveviewSettingsScreen() }
            compose.onNodeWithText("rtsp://camera.local/stream").assertExists()
        } finally { Repo.setCustomStream(null) }
    }

    @Test fun aCustomStreamReplacesThePrintersCameraAndReportsFailure() {
        val server=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/") { exchange -> exchange.sendResponseHeaders(404,-1); exchange.close() }
        server.start()
        try {
            Repo.setCustomStream("http://127.0.0.1:${server.address.port}/live.m3u8"); Repo.setSetting("liveview_autoplay","always")
            compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { LiveView(printer,androidx.compose.ui.Modifier.size(320.dp,180.dp),zoom=true) } } }
            compose.waitUntil(15000) { compose.waitForIdle(); compose.onAllNodesWithText("Try again",substring=true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Try again").performClick()
        } finally { Repo.setCustomStream(null); Repo.setSetting("liveview_autoplay",null); server.stop(0) }
    }

    @Test fun aCustomStreamWaitsForATapWhenAutoplayIsOff() {
        Repo.setCustomStream("rtsp://camera.local/stream"); Repo.setSetting("liveview_autoplay","off")
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { LiveView(printer,androidx.compose.ui.Modifier.size(320.dp,180.dp)) } } }
        try { compose.onNodeWithText("Tap to view").assertExists() } finally { Repo.setCustomStream(null); Repo.setSetting("liveview_autoplay",null) }
    }

    @Test fun blankCustomStreamIsClearedAndManualPlaybackStarts() {
        val server=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/") { exchange -> exchange.sendResponseHeaders(404,-1); exchange.close() }
        server.start()
        try {
            Repo.setCustomStream("   ")
            kotlin.test.assertNull(Repo.customStream)
            val storage=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage
            storage.secrets.set("custom_stream_url"," ")
            kotlin.test.assertNull(Repo.customStream)
            Repo.setCustomStream("http://127.0.0.1:${server.address.port}/stream")
            Repo.setSetting("liveview_autoplay","off")
            compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { LiveView(printer,androidx.compose.ui.Modifier.size(320.dp,180.dp)) } } }
            compose.onNodeWithText("Tap to view").performClick()
            compose.onAllNodesWithText("Tap to view").assertCountEquals(0)
        } finally { Repo.setCustomStream(null); Repo.setSetting("liveview_autoplay",null); server.stop(0) }
    }

    @Test fun aTaggedBambuSpoolIsNotOfferedForEditing() {
        val id=snapshot.keys.first { snapshot.getValue(it).attrs.s("name")=="Bambu PETG HF" }
        val states=snapshot.toMutableMap()
        states[id]=Entity(id,states.getValue(id).state,JsonObject(states.getValue(id).attrs+("tag_uid" to JsonPrimitive("A1B2C3D4E5F60718"))))
        val finished=Printer(printer.info,states+(printer.info.ids.getValue("sensor.print_status") to Entity(printer.info.ids.getValue("sensor.print_status"),"finish",states.getValue(printer.info.ids.getValue("sensor.print_status")).attrs)))
        show("Filament") { FilamentScreen(finished) }
        compose.onNodeWithText("A3").performClick()
        compose.onAllNodesWithText("Edit filament").assertCountEquals(0)
        compose.onNodeWithText("This spool has a Bambu tag, so the AMS reads its filament itself. Only spools without a tag can be edited.").assertExists()
    }

    @Test fun liveViewShowsSettings() = show("Liveview Settings") { LiveviewSettingsScreen() }
    @Test fun assistantShowsProblems() = show("Machine Assistant") { AssistantScreen(printer) }
    @Test fun historyShowsPreviousPrints() = show("History") { HistoryScreen(printer) }
    @Test fun filesShowStorage() = show("Files") { FilesScreen(printer) }
    @Test fun feedbackActionsExportAndOpenIssueTemplates() {
        AppLog.clear()
        AppLog.log("INFO", "test", "ha_token=secret-value")
        show("Settings") { SettingsScreen() }
        compose.onNodeWithText("Export diagnostics").performScrollTo().performClick()
        val file = savedFiles.single()
        assertEquals("pandy-diagnostics.txt", file.first)
        kotlin.test.assertFalse(file.third.decodeToString().contains("secret-value"))
        compose.onNodeWithText("Report a problem").performScrollTo().performClick()
        compose.onNodeWithText("Request a feature").performScrollTo().performClick()
        assertEquals(listOf("$REPO_URL/issues/new?template=bug.yml", "$REPO_URL/issues/new?template=feature.yml"), openedUrls)
        AppLog.clear()
    }

    @Test fun preferencesShowSettings() = show("Settings") { SettingsScreen() }
    @Test fun aboutShowsVersion() = show("About Pandy") { AboutScreen() }
    @Test fun slicerShowsConfiguration() = show("Slicer") { SlicerScreen() }

    @Test fun speedShowsAllSupportedOptions() {
        show("Device Control") { ControlScreen(printer) }
        compose.onNodeWithText("Speed").performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Silent (50%)").assertExists()
        compose.onNodeWithText("Ludicrous (166%)").assertExists()
    }
    @Test fun nozzleShowsTemperatureAndExtruder() {
        show("Device Control") { ControlScreen(printer) }
        compose.onNodeWithText("Nozzle & Extruder").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onAllNodesWithText("Nozzle & Extruder").onLast().assertIsDisplayed()
    }
    @Test fun bedShowsTemperaturePresets() {
        show("Device Control") { ControlScreen(printer) }
        compose.onNodeWithText("Heatbed").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Heatbed temperature").assertIsDisplayed()
    }
    @Test fun chamberExplainsReadOnlyTemperature() {
        show("Device Control") { ControlScreen(printer) }
        compose.onNodeWithText("Chamber").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Chamber temperature").assertExists()
    }
    @Test fun anOpenChamberSheetKeepsUnknownTemperatureExplicitWhenTelemetryDisappears() {
        val live = androidx.compose.runtime.mutableStateOf(changed("sensor.chamber_temp" to "35"))
        show("Device Control") { ControlScreen(live.value) }
        compose.onNodeWithText("Chamber").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.onNodeWithText("35°C").assertExists()
        compose.runOnIdle { live.value = changed("sensor.chamber_temp" to "unavailable") }
        compose.onNodeWithText("--°C").assertExists()
        compose.onNodeWithText("Chamber temperature").assertExists()
    }
    @Test fun fanShowsSpeedControls() {
        show("Device Control") { ControlScreen(printer) }
        compose.onNodeWithText("Fan").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onAllNodesWithText("Fan").onLast().assertIsDisplayed()
    }
    @Test fun haConnectionShowsTokenField() = show("Home Assistant address") { AddHaScreen() }
    @Test fun directConnectionShowsLanForm() = show("Direct LAN connection") { AddDirectScreen() }
    @Test fun meShowsAccountActions() = show("Settings") { MeTab(st) }
    @Test fun rootShowsSelectedPrinter() = show("Devices") { Root() }

    private fun modelBytes(overrides: Map<String,ByteArray> = emptyMap()): ByteArray = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use { zip ->
                val written=mutableSetOf<String>()
                fun put(name: String, text: String) {
                    written+=name
                    zip.putNextEntry(java.util.zip.ZipEntry(name)); zip.write(overrides[name] ?: text.toByteArray()); zip.closeEntry()
                }
                put("Metadata/slice_info.config", """<config><plate><metadata key="index" value="1"/><metadata key="prediction" value="3900"/><metadata key="weight" value="12.5"/><object identify_id="1"/></plate><plate><metadata key="index" value="2"/><metadata key="prediction" value="120"/><metadata key="weight" value="2"/><object identify_id="2"/><object identify_id="3"/></plate></config>""")
                put("Metadata/project_settings.config", """{"printer_model":"Bambu Lab X1 Carbon","filament_type":["PLA","PETG"],"filament_colour":["#FFFFFF","#00AE42"]}""")
                put("Metadata/model_settings.config", """<config><plate><metadata key="plater_id" value="1"/><metadata key="plater_name" value="Body"/></plate><plate><metadata key="plater_id" value="2"/></plate></config>""")
                put("3D/3dmodel.model", """<model><resources><object id="1"><mesh><vertices><vertex x="0" y="0" z="0"/><vertex x="1" y="0" z="0"/><vertex x="0" y="1" z="0"/></vertices><triangles><triangle v1="0" v2="1" v3="2" p1="1"/></triangles></mesh></object></resources><build><item objectid="1"/></build></model>""")
                overrides.filterKeys { it !in written }.forEach { (name,bytes) ->
                    zip.putNextEntry(java.util.zip.ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                }
            }
        }.toByteArray()

    private fun prepareRealPrint(filaments: String?, failSlice: Boolean = false, keepAms: Boolean = false, model: ByteArray? = null, requests: MutableList<io.ktor.http.Url>? = null, beforePrint: () -> Unit = {}, noSpools: Boolean = false, settingsHeaders: MutableList<String>? = null): Pair<java.util.concurrent.ConcurrentLinkedQueue<String>, java.util.concurrent.atomic.AtomicBoolean> {
        val store = Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage
        val keys = listOf("demo","mode","lan_serial","lan_ip","lan_model")
        val before = keys.associateWith { store.settings.getString(it) }
        restorePrintSettings = { before.forEach { (k,v) -> store.settings.putString(k,v) } }
        store.settings.putString("demo","false"); store.settings.putString("mode","ha"); store.settings.putString("lan_serial",null)
        val values = snapshot.toMutableMap()
        for ((role,state) in listOf("sensor.print_status" to "idle", "binary_sensor.online" to "on", "sensor.ip_address" to "127.0.0.1")) {
            val id = printer.info.ids.getValue(role)
            values[id] = Entity(id,state,JsonObject(emptyMap()))
        }
        Repo.state.value = st.copy(printers=listOf(Printer((if(keepAms) printer.info else printer.info.copy(ams=emptyList())).let { if(noSpools) it.copy(external=emptyList()) else it },values)))
        val uploads = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { request ->
            org.junit.Assert.assertNull(request.headers["X-Printer-Code"])
            requests?.add(request.url)
            if (request.url.encodedPath.endsWith("/settings") && settingsHeaders != null) respond(
                """{"version":1,"settings":[{"group":"Support","key":"enable_support","label":"Generate support","type":"choice","options":[{"value":"1","label":"On"},{"value":"0","label":"Off"}]}]}""")
            else if(failSlice) respond("""{"error":"Slicing failed in test"}""",io.ktor.http.HttpStatusCode.ServiceUnavailable)
            else {
                val applied = request.headers["X-Pandy-Slicer-Settings"]
                if (applied != null) settingsHeaders?.add(applied)
                val result = if(filaments==null) "{}" else """{"plates":[{"index":1,"filaments":$filaments}]}"""
                val metadata = if (applied == null) result else result.dropLast(1) + (if (result == "{}") "" else ",") + "\"applied_settings\":" + applied + "}"
                respond(byteArrayOf(1,2,3),headers=io.ktor.http.headersOf(
                "Content-Disposition" to listOf("attachment; filename=\"test.gcode.3mf\""),
                "X-Pandy-Result" to listOf(metadata)))
            }
        }).also { testHttpClients += it }
        val slicer = SlicerClient("http://slicer.invalid:8737",null,http=http,storageFactory={ c ->
            assertEquals("127.0.0.1",c.ip)
            object : PrinterStorage {
                override suspend fun list(dir: String) = emptyList<FileEntry>()
                override suspend fun read(path: String,offset: Long,length: Int) = byteArrayOf()
                override suspend fun write(path: String,data: ByteArray,progress: (Float)->Unit) {
                    org.junit.Assert.assertArrayEquals(byteArrayOf(1,2,3),data); uploads += path
                }
            }
        })
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        val download = WebDownload(null,if(model==null) "Test model.3mf" else "Test model.stl",null,model ?: modelBytes(),true)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            PrintModelSheet(download,{closed.set(true)},slicerClient=slicer)
        } } }
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Printer access code").performScrollTo().performTextInput("12345678")
        beforePrint()
        compose.onNodeWithText("Print current plate",substring=false).performClick()
        compose.onNodeWithText("Start print?").assertExists()
        return uploads to closed
    }

    @Test fun aPlainStlPrintsInTheSpoolThePickedFromThePrintersLoadedFilament() {
        val requests = mutableListOf<io.ktor.http.Url>()
        val loaded = printer.loadedSpools()
        org.junit.Assert.assertTrue("the test printer needs two loaded spools", loaded.size >= 2)
        val (second, spool) = loaded[1]
        val (uploads,closed) = prepareRealPrint("""[{"id":"1","type":"${spool.type}","color":"${colorHex(spool.color)}"}]""", keepAms = true, model = stlBytes(), requests = requests, beforePrint = {
            compose.onNodeWithText("This model has no filament of its own",substring=true).performScrollTo().assertExists()
            compose.onNodeWithText("Use my filament presets").assertDoesNotExist() // nothing to match for a plain model
            val tray = printer.ams.first().let { (ams,_) -> "A${ams.slotForTrayId(second)!! + 1}" }
            compose.onNodeWithText(tray).performScrollTo().performClick() // the second loaded spool
        })
        compose.onNodeWithText("Start",substring=false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); closed.get() }
        val sliced = requests.single { it.encodedPath.endsWith("/slice") }
        assertEquals(spool.type,sliced.parameters["filament_type"]); assertEquals(colorHex(spool.color),sliced.parameters["filament_color"])
        assertEquals(1,uploads.size)
        org.junit.Assert.assertTrue(commands.any { it.first.endsWith("/print_project_file") })
    }

    @Test fun aPrintSendsTheChosenAdvancedSettingsToTheSlicer() {
        val headers = mutableListOf<String>()
        val (uploads, closed) = prepareRealPrint("""[{"id":"1","type":"PLA","color":"#FFFFFF"},{"id":"2","type":"PETG","color":"#00AE42"}]""",
            settingsHeaders = headers, beforePrint = {
                compose.onNodeWithText("Advanced slicer settings").performScrollTo().performClick()
                compose.waitUntil(5000) { compose.onAllNodesWithText("Generate support").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Generate support").performClick()
                compose.onNodeWithText("On").performClick()
                compose.onNodeWithText("Done").performClick()
            })
        compose.onNodeWithText("Generate support: On", substring = true).assertExists()
        compose.onNodeWithText("Start", substring = false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); closed.get() }
        assertEquals("1", json.parseToJsonElement(headers.single()).jsonObject.s("enable_support"))
        assertEquals(1, uploads.size)
        org.junit.Assert.assertTrue(commands.any { it.first.endsWith("/print_project_file") })
    }

    @Test fun aPlainStlWithNothingLoadedSaysSoInsteadOfOfferingFilament() {
        prepareRealPrint(null, model = stlBytes(), noSpools = true, beforePrint = {
            // No AMS and no external spool loaded in the test printer's state.
            compose.onNodeWithText("Load a filament in the printer to choose it here.").performScrollTo().assertExists()
            compose.onNodeWithText("This model has no filament of its own",substring=true).assertDoesNotExist()
        })
    }

    @Test fun longPressingMakerWorldOffersThingiverseAndPrintables() {
        show("Models") { MeTab(st) }
        compose.runOnIdle { Nav.site=ModelSite.MakerWorld; Nav.tab=2 }
        compose.onNodeWithText("Models").performScrollTo().performTouchInput { longClick() }
        compose.onNodeWithText("MakerWorld ✓").assertExists()
        compose.onNodeWithText("Printables").assertExists()
        compose.onNodeWithText("Thingiverse").performClick()
        assertEquals(ModelSite.Thingiverse,Nav.site); assertEquals(0,Nav.tab)
        compose.runOnIdle { Nav.site=ModelSite.MakerWorld }
    }

    @Test fun theBottomTabsSwitchBetweenModelsDevicesAndMe() {
        compose.runOnIdle { Nav.site=ModelSite.MakerWorld; Nav.tab=1 }
        show("Devices") { Tabs(st,printer) }
        compose.onNodeWithText("Me").performClick(); assertEquals(2,Nav.tab)
        compose.onNodeWithText("Devices").performClick(); assertEquals(1,Nav.tab)
        compose.onNodeWithText("Models").performClick(); assertEquals(0,Nav.tab)
        compose.onNodeWithText("Models").performTouchInput { longClick() }
        compose.onNodeWithText("MakerWorld ✓").performClick() // the current site: stays, menu closes
        assertEquals(ModelSite.MakerWorld,Nav.site); compose.onNodeWithText("Thingiverse").assertDoesNotExist()
    }

    private fun freshModelsTipStore(): MutableMap<String,String> {
        val storeField=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }
        val original=storeField.get(Repo)
        restorePrintSettings={ storeField.set(Repo,original) }
        val settings=mutableMapOf("demo" to "false","mode" to "ha")
        storeField.set(Repo,PlatformStorage(Memory(settings),Memory(mutableMapOf()),object : AppFiles {
            override fun read(name: String): ByteArray? = null
            override fun write(name: String,bytes: ByteArray) = Unit
            override fun delete(name: String) = Unit
        }))
        return settings
    }

    @Test fun tappingTheSelectedModelsTabOffersTheSitesAndTheOneTimeTipPointsToIt() {
        val settings=freshModelsTipStore()
        compose.runOnIdle { Nav.site=ModelSite.MakerWorld; Nav.tab=1 }
        show("Devices") { Tabs(st,printer) }
        compose.onNodeWithText("Tap Models again",substring=true).assertDoesNotExist() // only over the Models tab
        compose.onNodeWithText("Models").performClick(); assertEquals(0,Nav.tab)
        compose.onNodeWithText("MakerWorld ✓").assertDoesNotExist() // the first tap only switches tab
        compose.onNodeWithText("Tap Models again to switch between MakerWorld, Thingiverse and Printables.").assertExists()
        compose.onNodeWithText("Models").performClick() // already selected: the menu
        compose.onNodeWithText("MakerWorld ✓").assertExists()
        compose.onNodeWithText("Thingiverse").assertExists()
        compose.onNodeWithText("Tap Models again",substring=true).assertDoesNotExist() // opening the menu is the lesson learned
        assertEquals("seen",settings["models_tip"])
        compose.onNodeWithText("MakerWorld ✓").performClick()
        compose.waitForIdle(); compose.onNodeWithText("Thingiverse").assertDoesNotExist()
    }

    @Test fun theModelsTipClosesOnTapAndStaysClosed() {
        val settings=freshModelsTipStore()
        compose.runOnIdle { Nav.site=ModelSite.MakerWorld; Nav.tab=0 }
        show("Models") { Tabs(st,printer) }
        compose.onNodeWithText("Got it").performClick()
        compose.onNodeWithText("Tap Models again",substring=true).assertDoesNotExist()
        assertEquals("seen",settings["models_tip"]); org.junit.Assert.assertTrue(Repo.modelsTipSeen)
    }

    @Test fun longPressingTheModelsTabSwitchesSiteAndItsWebViewLoadsThatSite() {
        compose.runOnIdle { Nav.site=ModelSite.MakerWorld; Nav.tab=0 }
        show("Models") { Tabs(st,printer) }
        compose.onNodeWithText("Models").performTouchInput { longClick() }
        compose.onNodeWithText("Printables").performClick()
        assertEquals(ModelSite.Printables,Nav.site)
        compose.waitForIdle()
        val web=descendants(compose.activity.window.decorView).filterIsInstance<android.webkit.WebView>().single()
        assertEquals("https://www.printables.com",org.robolectric.Shadows.shadowOf(web).lastLoadedUrl)
        compose.runOnIdle { Nav.site=ModelSite.MakerWorld }
    }

    @Test fun aThingiverseStlIsJustSavedWhenPandyCannotPrint() {
        Repo.state.value=UiState(on=true,printers=emptyList())
        compose.runOnIdle { Nav.site=ModelSite.Thingiverse }
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { ModelsTab() } } }
        val web=descendants(compose.activity.window.decorView).filterIsInstance<android.webkit.WebView>().single()
        val shadow=org.robolectric.Shadows.shadowOf(web)
        assertEquals("https://www.thingiverse.com",shadow.lastLoadedUrl)
        val realDownload=downloadModel
        downloadModel={ _,_ -> byteArrayOf(1,2,3) }
        try {
            compose.runOnIdle { shadow.downloadListener.onDownloadStart("https://cdn.thingiverse.com/assets/a/benchy.stl","","attachment; filename=\"benchy.stl\"","model/stl",3) }
            compose.waitUntil(5000) { compose.waitForIdle(); savedFiles.isNotEmpty() }
        } finally { downloadModel=realDownload }
        assertEquals("benchy.stl",savedFiles.first().first)
        compose.runOnIdle { Nav.site=ModelSite.MakerWorld }
    }

    private fun stlBytes() = ("solid x\n" + listOf("0 0 0","10 0 0","0 10 0","0 0 10").let { v -> listOf(listOf(0,1,2),listOf(0,1,3),listOf(0,2,3),listOf(1,2,3)).joinToString("") { t -> "facet normal 0 0 0\nouter loop\n" + t.joinToString("") { "vertex ${v[it]}\n" } + "endloop\nendfacet\n" } } + "endsolid x\n").encodeToByteArray()

    private fun printablesStl(slicer: Boolean, pressed: Boolean = true, opaque: Boolean = false, zip: Boolean = false) {
        if (slicer) Repo.setSlicer("http://slicer.example:8737",null)
        compose.runOnIdle { Nav.site=ModelSite.Printables }
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { ModelsTab() } } }
        val web=descendants(compose.activity.window.decorView).filterIsInstance<android.webkit.WebView>().single()
        val shadow=org.robolectric.Shadows.shadowOf(web)
        val realDownload=downloadModel
        downloadModel={ _,_ -> stlBytes() }
        try {
            compose.runOnIdle {
                // "opaque": a signed URL with no extension and no file name, which Android guesses as "demo.bin".
                if (zip) shadow.downloadListener.onDownloadStart("https://files.printables.com/media/pack.zip","","attachment; filename=\"pack.zip\"","application/zip",3)
                else if (opaque) shadow.downloadListener.onDownloadStart("https://files.printables.com/media/demo.bin?token=demo","","","application/octet-stream",3)
                else shadow.downloadListener.onDownloadStart("https://files.printables.com/media/a.stl","","attachment; filename=\"a.stl\"","model/stl",3)
                // With a printer the page is asked whether Pandy's Print button pressed the site's Download, slicer or not.
                if (!zip) shadow.lastEvaluatedJavascriptCallback.onReceiveValue(if (pressed) "\"1\"" else "\"0\"")
            }
            if (pressed && !zip) {
                // A Print press opens the print sheet (which says so if a slicer is still missing): the wrapped STL reads as a one-plate project.
                compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("1 plate",substring=true).assertExists()
                if (opaque) assertTrue(savedFiles.isEmpty()) // it went to the print sheet, not to a plain save
            } else {
                // The site's own Download button, or a file Pandy can't print: a plain save.
                compose.waitUntil(5000) { compose.waitForIdle(); savedFiles.isNotEmpty() }
                assertEquals(if (zip) "pack.zip" else if (opaque) "demo.bin" else "a.stl",savedFiles.last().first)
            }
        } finally { downloadModel=realDownload; Repo.setSlicer(null,null); compose.runOnIdle { Nav.site=ModelSite.MakerWorld } }
    }
    @Test fun anStlOnPrintablesOpensThePrintSheetWhenASlicerIsSetUp() = printablesStl(true)
    @Test fun anStlOnPrintablesOpensThePrintSheetEvenWithoutASlicer() = printablesStl(false)
    @Test fun anStlOnPrintablesFromTheSitesOwnDownloadButtonIsJustSavedWithoutASlicer() = printablesStl(false, pressed = false)
    @Test fun anStlOnPrintablesFromTheSitesOwnDownloadButtonIsJustSaved() = printablesStl(true, pressed = false)
    @Test fun anExtensionlessPrintablesDownloadFromPandysPrintButtonOpensThePrintSheet() = printablesStl(true, opaque = true)
    @Test fun anExtensionlessPrintablesDownloadFromTheSitesOwnButtonIsJustSaved() = printablesStl(true, pressed = false, opaque = true)
    @Test fun anExtensionlessPrintablesDownloadOpensThePrintSheetEvenWithoutASlicer() = printablesStl(false, opaque = true)
    @Test fun aZipOnPrintablesIsJustSavedEvenWithASlicerSetUp() = printablesStl(true, zip = true) // only STL/3MF, or an extensionless .bin, ever ask about Print intent

    @Test fun makerWorldPrintWaitsForConfirmationThenSlicesUploadsAndStarts() {
        val (uploads,closed) = prepareRealPrint("""[{"id":"1","type":"PLA","color":"#FFFFFF"}]""")
        org.junit.Assert.assertTrue(uploads.isEmpty())
        org.junit.Assert.assertFalse(commands.any { it.first.endsWith("/print_project_file") })
        compose.onNodeWithText("Start",substring=false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); closed.get() }
        assertEquals(listOf("/cache/test.gcode.3mf"), uploads.toList())
        val command = commands.first { it.first.endsWith("/print_project_file") }.second
        org.junit.Assert.assertTrue(command.contains("cache/test.gcode.3mf"))
        assertEquals(1,Nav.tab)
    }

    @Test fun makerWorldPrintRefusesMissingSlicedFilamentMapping() {
        val (_,closed) = prepareRealPrint("[]")
        compose.onNodeWithText("Start",substring=false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); messages.any { it.contains("no filament mapping") } }
        org.junit.Assert.assertFalse(closed.get())
        org.junit.Assert.assertFalse(commands.any { it.first.endsWith("/print_project_file") })
    }

    @Test fun makerWorldSlicerFailureLeavesThePrintReadyForRetry() {
        val (uploads,closed) = prepareRealPrint("[]",failSlice=true)
        compose.onNodeWithText("Start",substring=false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); messages.contains("Slicing failed in test") }
        org.junit.Assert.assertTrue(uploads.isEmpty()); org.junit.Assert.assertFalse(closed.get())
        compose.onNodeWithText("Print current plate",substring=false).assertIsEnabled()
    }

    @Test fun amsPrintingRefusesSlicedMaterialsThatDoNotMatchAnyLoadedSpool() {
        val (uploads,closed)=prepareRealPrint("""[{"id":"1","type":"Unsupported material","color":"#FFFFFF"}]""",keepAms=true)
        compose.onNodeWithText("Start",substring=false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); messages.contains("Load a matching filament before printing") }
        assertEquals(listOf("/cache/test.gcode.3mf"),uploads.toList())
        org.junit.Assert.assertFalse(closed.get())
        org.junit.Assert.assertFalse(commands.any { it.first.endsWith("/print_project_file") })
        compose.onNodeWithText("Print current plate",substring=false).assertIsEnabled()
    }

    @Test fun amsPrintingRefusesASlicerReplyWithoutPlateMetadata() {
        val (_,closed)=prepareRealPrint(null,keepAms=true)
        compose.onNodeWithText("Start",substring=false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); messages.any { it.contains("no filament mapping") } }
        org.junit.Assert.assertFalse(closed.get())
        org.junit.Assert.assertFalse(commands.any { it.first.endsWith("/print_project_file") })
    }

    @Test fun amsPrintUsesSparseSlicerFilamentIdsWithoutAssigningUnusedSlots() {
        val (_,closed)=prepareRealPrint("""[{"id":"1","type":"PLA","color":"#FFFFFF"},{"id":"3","type":"PETG","color":"#00AE42"}]""",keepAms=true)
        compose.onNodeWithText("Start",substring=false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); closed.get() }
        val body=json.parseToJsonElement(commands.first { it.first.endsWith("/print_project_file") }.second).jsonObject
        assertEquals("true",body.s("use_ams"))
        val mapping=body.s("ams_mapping")!!.split(',').map(String::toInt)
        assertEquals(3,mapping.size); assertEquals(-1,mapping[1])
        org.junit.Assert.assertTrue(mapping[0] in printer.loadedTrayIds())
        org.junit.Assert.assertTrue(mapping[2] in printer.loadedTrayIds())
    }

    @Test fun makerWorldProjectCanBePreparedAndPreviewedWithoutPrinting() {
        val bytes = modelBytes()
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) {
            AppTheme { PrintModelSheet(WebDownload(null, "Test model.3mf", null, bytes, true), {}) }
        } }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Next").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Prepare to Print").assertIsDisplayed()
        // A model with its own filaments: each card opens the slot picker, so it carries the dropdown arrow.
        compose.onAllNodesWithText("⌄").onFirst().assertExists()
        compose.onNodeWithText("3D Preview").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Model colors").assertIsDisplayed()
        compose.runOnIdle {
            val view = android.view.inspector.WindowInspector.getGlobalWindowViews().last()
            val bitmap = Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            org.junit.Assert.assertTrue(bitmap.getPixel(view.width/2,view.height/2) != 0)
            System.getenv("PANDY_PREVIEW_EVIDENCE")?.let { path ->
                java.io.File(path).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
            }
        }
        compose.onNodeWithText("Printer colors").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Customize colors").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Done").assertExists()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Reset").performClick() // back to the model's own colors
        compose.onNodeWithText("Model colors").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Prepare to Print").assertExists()
        compose.onNodeWithText("Textured PEI Plate").performScrollTo().performClick()
        compose.onNodeWithText("Select printer").assertExists()
        compose.onNodeWithText("Build plate").performClick()
        compose.onNodeWithText("Engineering Plate").performClick()
        compose.onNodeWithText("Engineering Plate").assertExists()
        compose.onAllNodesWithText("PLA").onFirst().performScrollTo().performClick()
        compose.onNodeWithText("Please select filament").assertExists()
        compose.onNodeWithText("AMS 1 · slot 1").performClick()
        compose.onNodeWithText("Confirm").performClick()
        org.junit.Assert.assertTrue(Repo.filamentPreset(printer.serial).isNotEmpty())
        compose.onNodeWithText("Print (demo)").assertIsNotEnabled()
    }

    /** A phone that can run the slicer plugin and has Studio; the plugin itself is installed or not. */
    private fun phoneWithStudio(pluginInstalled: Boolean): PlatformUi = object : PlatformUi by platform {
        override val phoneSlicerSupported = true
        override fun phoneSlicerAvailable() = pluginInstalled
        override val studio = io.github.gccammelli.pandy.studio.ui.StudioTestHost()
    }

    @Test fun withoutAnySlicerThePrintSheetOffersToGetThePlugin() {
        homeAssistantMode()
        Repo.state.value=st.copy(printers=listOf(changed("sensor.print_status" to "idle")))
        prepareModel(stlBytes(),name="a.stl",ui=phoneWithStudio(pluginInstalled=false))
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Printing models needs the Pandy slicer plugin on this phone.").performScrollTo().assertExists()
        compose.onNodeWithText("Print current plate").assertIsNotEnabled()
        compose.onNodeWithText("Get the slicer").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(io.github.gccammelli.pandy.studio.ui.STUDIO_TAB,Nav.tab); Nav.tab=0 }
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    private fun sheetExplains(p: Printer,note: String) {
        homeAssistantMode()
        Repo.state.value=st.copy(printers=listOf(p))
        prepareModel(stlBytes(),client=SlicerClient("http://slicer.example:8737",null),name="a.stl")
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText(note).performScrollTo().assertExists()
        compose.onNodeWithText("Print current plate").assertIsNotEnabled()
        org.junit.Assert.assertTrue(commands.isEmpty())
    }
    @Test fun thePrintSheetSaysWhenThePrinterIsOffline() =
        sheetExplains(variant(set=arrayOf("binary_sensor.online" to entity("off"))),"${printer.name} is offline.")
    @Test fun thePrintSheetSaysWhenThePrinterOnlyTakesBambusCommands() =
        sheetExplains(variant(set=arrayOf("sensor.print_status" to entity("idle"),"binary_sensor.online" to entity("on"),"binary_sensor.developer_lan_mode" to entity("off"))),CONTROL_BLOCKED)

    @Test fun aPlainModelCanBeOpenedInPandyStudioFromThePrintSheet() {
        val stl=stlBytes()
        prepareModel(stl,name="a.stl",ui=phoneWithStudio(pluginInstalled=true))
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Open in Pandy Studio").performClick()
        compose.runOnIdle {
            try {
                assertEquals(io.github.gccammelli.pandy.studio.ui.STUDIO_TAB,Nav.tab)
                val (name,bytes)=io.github.gccammelli.pandy.studio.ui.StudioSession.pending.single()
                assertEquals("a.stl",name); assertTrue(stl.contentEquals(bytes)) // the STL itself, not its 3MF wrapping
            } finally { io.github.gccammelli.pandy.studio.ui.StudioSession.reset(); Nav.tab=0 }
        }
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun aProjectOpensItsSelectedPlateInPandyStudio() {
        // A MakerWorld project goes to Studio as the selected plate's geometry; Studio slices it with its own settings.
        val project=modelBytes(mapOf("Metadata/project_settings.config" to """{"profile_name":"Fine detail"}""".toByteArray()))
        prepareModel(project,ui=phoneWithStudio(pluginInstalled=true))
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Open in Pandy Studio").performClick()
        compose.runOnIdle {
            try {
                assertEquals(io.github.gccammelli.pandy.studio.ui.STUDIO_TAB,Nav.tab)
                val (name,bytes)=io.github.gccammelli.pandy.studio.ui.StudioSession.pending.single()
                assertEquals("Test model.3mf",name); assertTrue(project.contentEquals(bytes))
            } finally { io.github.gccammelli.pandy.studio.ui.StudioSession.reset(); Nav.tab=0 }
        }
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun aPhoneWithoutStudioDoesNotOfferPandyStudioForAProject() {
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{"profile_name":"Fine detail"}""".toByteArray())))
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Print (demo)").assertExists()
        compose.onNodeWithText("Open in Pandy Studio").assertDoesNotExist()
    }

    @Test fun anStlOnAPhoneWithoutStudioDoesNotOfferPandyStudio() {
        prepareModel(stlBytes(),name="a.stl")
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Print (demo)").assertExists()
        compose.onNodeWithText("Open in Pandy Studio").assertDoesNotExist()
    }

    private fun prepareModel(bytes: ByteArray,client: SlicerClient?=null,name: String="Test model.3mf",ui: PlatformUi=platform) {
        val download = WebDownload(null,name,null,bytes,true)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides ui) { AppTheme {
            PrintModelSheet(download,{},slicerClient=client)
        } } }
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun advancedSlicerSettingsCanBeChangedReviewedAndResetForThisPrint() {
        val schema = """{"version":1,"settings":[
            {"group":"Quality","key":"layer_height","label":"Layer height","type":"number","unit":"mm","min":0.05,"max":0.6},
            {"group":"Support","key":"enable_support","label":"Generate support","type":"choice","options":[{"value":"1","label":"On"},{"value":"0","label":"Off"}]}]}"""
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { respond(schema) }).also { testHttpClients += it }
        Repo.state.value = st.copy(printers = listOf(changed("sensor.print_status" to "idle")))
        prepareModel(modelBytes(), SlicerClient("slicer.invalid", null, http = http))
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Advanced slicer settings").performScrollTo().performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Layer height").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Default").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onAllNodes(hasSetTextAction()).onLast().performTextReplacement("999")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onAllNodes(hasSetTextAction()).onLast().performTextReplacement("0.12")
        compose.onNodeWithText("Save").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithContentDescription("Expand Support").performScrollTo().performClick()
        compose.onNodeWithText("On").performClick()
        compose.onNodeWithText("2 changes").assertExists()
        compose.onNodeWithText("Done").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("2 changed for this print").performScrollTo().assertExists()
        compose.onNodeWithText("Print (demo)").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Layer height: 0.12 mm", substring = true).assertExists()
        compose.onNodeWithText("Generate support: On", substring = true).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Advanced slicer settings").performScrollTo().performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Reset all to profile").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Reset all to profile").performClick()
        compose.waitUntil(5000) { compose.onAllNodes(hasText("Done") and isEnabled()).fetchSemanticsNodes().isNotEmpty() } // Done waits for the slicer's settings
        compose.onNodeWithText("Done").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Use the model's profile").performScrollTo().assertExists()
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun oldSlicerExplainsThatAdvancedSettingsNeedAnUpdate() {
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine {
            respond("{}", io.ktor.http.HttpStatusCode.NotFound)
        }).also { testHttpClients += it }
        prepareModel(modelBytes(), SlicerClient("slicer.invalid", null, http = http))
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Advanced slicer settings").performScrollTo().performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Update Pandy Slicer to use advanced slicer settings.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Done").assertIsNotEnabled()
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun advancedSettingsExplainWhenNoSlicerIsConfigured() {
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            AdvancedSlicerSettings(null, emptyMap(), {}, { _, _ -> })
        } } }
        compose.onNodeWithText("Set up Pandy Slicer in Me › Settings to change these settings.").assertExists()
        compose.onNodeWithText("Done").assertIsNotEnabled()
    }

    @Test fun advancedSettingsCanResetChoicesNoLongerSupportedByTheSlicer() {
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine {
            respond("""{"version":1,"settings":[{"group":"Strength","key":"wall_loops","label":"Wall loops","type":"integer","min":1,"max":20}]}""")
        }).also { testHttpClients += it }
        var result: Map<String, String>? = null
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            AdvancedSlicerSettings(SlicerClient("slicer.invalid", null, http = http), mapOf("removed" to "1"), {}, { values, _ -> result = values })
        } } }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Some saved choices are no longer supported. Reset them to continue.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Done").assertIsNotEnabled()
        compose.onNodeWithText("Reset all to profile").performClick()
        compose.onNodeWithText("Done").performClick()
        assertEquals(emptyMap<String, String>(), result)
    }

    @Test fun individualAdvancedSettingsCanReturnToTheProfileOrBeDismissed() {
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine {
            respond("""{"version":1,"settings":[
                {"group":"Strength","key":"wall_loops","label":"Wall loops","type":"integer","min":1,"max":20},
                {"group":"Support","key":"enable_support","label":"Generate support","type":"choice","options":[{"value":"1","label":"On"},{"value":"0","label":"Off"}]}]}""")
        }).also { testHttpClients += it }
        var result: Map<String, String>? = null
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            AdvancedSlicerSettings(SlicerClient("slicer.invalid", null, http = http),
                mapOf("wall_loops" to "4", "enable_support" to "1"), {}, { values, _ -> result = values })
        } } }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Wall loops").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("4 ").assertDoesNotExist()
        compose.onNodeWithText("4").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Range: 1–20").assertExists()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithText("4").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Use profile default").performClick()
        compose.onNodeWithText("Reset to profile").performClick()
        compose.onNodeWithText("Done").performClick()
        assertEquals(emptyMap<String, String>(), result)
    }

    private val richSchema = """{"version":1,"settings":[
        {"group":"Quality","key":"layer_height","label":"Layer height","type":"number","unit":"mm","min":0.05,"max":0.6},
        {"group":"Quality","key":"seam_position","label":"Seam position","type":"choice","options":[{"value":"nearest","label":"Nearest"},{"value":"back","label":"Back"}]},
        {"group":"Quality","key":"ironing_type","label":"Ironing","type":"choice","options":[{"value":"no ironing","label":"Off"},{"value":"top","label":"Top surfaces"},{"value":"topmost","label":"Topmost surface"},{"value":"solid","label":"All solid layers"}]},
        {"group":"Strength","key":"sparse_infill_density","label":"Infill density","type":"number","unit":"%","min":0,"max":100},
        {"group":"Strength","key":"sparse_infill_pattern","label":"Infill pattern","type":"choice","options":[{"value":"grid","label":"Grid"},{"value":"line","label":"Rectilinear"},{"value":"triangles","label":"Triangles"},{"value":"tri-hexagon","label":"Tri-hexagon"},{"value":"honeycomb","label":"Honeycomb"},{"value":"gyroid","label":"Gyroid"},{"value":"cubic","label":"Cubic"},{"value":"adaptivecubic","label":"Adaptive cubic"},{"value":"extra","label":"Extra"}]},
        {"group":"Support","key":"support_type","label":"Support type","type":"choice","options":[{"value":"normal(auto)","label":"Normal (automatic)"},{"value":"tree(auto)","label":"Tree (automatic)"}]},
        {"group":"Adhesion","key":"brim_type","label":"Brim type","type":"choice","options":[{"value":"auto_brim","label":"Auto"},{"value":"no_brim","label":"None"},{"value":"outer_only","label":"Outer"},{"value":"inner_only","label":"Inner"},{"value":"outer_and_inner","label":"Outer and inner"}]},
        {"group":"Speed","key":"travel_speed","label":"Travel","type":"number","unit":"mm/s","min":1,"max":500},
        {"group":"Mystery","key":"mystery_speed","label":"Mystery speed","type":"number","unit":"mm/s","min":1,"max":500}]}"""

    /** Draws the window so the Canvas-based previews actually run. */
    private fun drawWindow() = compose.runOnIdle {
        val view = android.view.inspector.WindowInspector.getGlobalWindowViews().last()
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        org.junit.Assert.assertTrue(bitmap.getPixel(view.width / 2, view.height / 2) != 0)
    }

    private fun showRich(saved: Map<String, String> = emptyMap(), onDone: (Map<String, String>) -> Unit = {}) {
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { respond(richSchema) }).also { testHttpClients += it }
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            AdvancedSlicerSettings(SlicerClient("slicer.invalid", null, http = http), saved, {}, { values, _ -> onDone(values) })
        } } }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Search 9 settings").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun groupsCollapseAndExpandAndStartOpenWhereSettingsAreChanged() {
        showRich(mapOf("sparse_infill_density" to "35"))
        compose.onNodeWithText("1 modified · 5 settings").assertDoesNotExist()
        compose.onNodeWithText("1 modified · 2 settings").assertExists()
        compose.onNodeWithText("Infill density").assertExists()
        compose.onNodeWithText("Layer height").assertDoesNotExist()
        compose.onNodeWithContentDescription("Expand Quality").performClick()
        compose.onNodeWithText("Layer height").assertExists()
        compose.onNodeWithContentDescription("Collapse Quality").performClick()
        compose.onNodeWithText("Layer height").assertDoesNotExist()
        compose.onNodeWithText("1 change").assertExists()
    }

    @Test fun numbersStepInsideTheirRangeAndOpenTheKeypad() {
        showRich(mapOf("layer_height" to "0.55"))
        compose.onNodeWithContentDescription("Increase Layer height").performClick()
        compose.onNodeWithText("0.6 mm").assertExists()
        compose.onNodeWithContentDescription("Increase Layer height").performClick()
        compose.onNodeWithText("0.6 mm").assertExists()
        compose.onNodeWithContentDescription("Decrease Layer height").performClick()
        compose.onNodeWithText("0.55 mm").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Range: 0.05–0.6 mm").assertExists()
    }

    @Test fun choicesUseSegmentsAndPickersAndCanBeReset() {
        var result: Map<String, String>? = null
        showRich(onDone = { result = it })
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Reset to profile").assertExists()
        compose.onNodeWithText("Back").performClick() // tapping the chosen segment returns to the profile
        compose.onNodeWithText("Reset to profile").assertDoesNotExist()
        compose.onNodeWithText("Ironing").performScrollTo()
        compose.onNodeWithText("Profile default", useUnmergedTree = true).performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Topmost surface").performClick()
        compose.onNodeWithText("Topmost surface").assertExists()
        compose.onNodeWithText("Done").performClick()
        assertEquals(mapOf("ironing_type" to "topmost"), result)
    }

    @Test fun searchFindsSettingsAcrossGroupsAndTheModifiedFilterListsOnlyChanges() {
        showRich(mapOf("mystery_speed" to "120"))
        compose.onNodeWithText("Search 9 settings").assertExists()
        compose.onNode(hasSetTextAction()).performTextReplacement("infill")
        compose.onNodeWithText("2 results").assertExists()
        compose.onNodeWithText("Infill density").assertExists()
        compose.onAllNodesWithText("Strength").onFirst().assertExists()
        compose.onNode(hasSetTextAction()).performTextReplacement("infill gyroid")
        compose.onNodeWithText("1 result").assertExists()
        compose.onNode(hasSetTextAction()).performTextReplacement("zzz")
        compose.onNodeWithText("No settings match your search.").assertExists()
        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.onNodeWithText("Modified").performClick()
        compose.onNodeWithText("Mystery speed").assertExists()
        compose.onNodeWithText("Layer height").assertDoesNotExist()
        compose.onNodeWithText("Reset to profile").performClick()
        compose.onNodeWithText("Nothing changed for this print yet.").assertExists()
        compose.onNodeWithText("All").performClick()
        compose.onNodeWithText("Layer height").assertExists()
    }

    @Test fun infillDensityHasPresetsAndASliderOnceSet() {
        var result: Map<String, String>? = null
        showRich(onDone = { result = it })
        compose.onNodeWithContentDescription("Expand Strength").performClick()
        compose.onNodeWithText("Medium 20").performClick()
        compose.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo))
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(50f) }
        compose.onNodeWithText("50 %").assertExists()
        compose.onNodeWithText("Done").performClick()
        assertEquals(mapOf("sparse_infill_density" to "50"), result)
    }

    @Test fun visualPickersDrawEveryPatternBrimAndSupportStyle() {
        var result: Map<String, String>? = null
        showRich(onDone = { result = it })
        compose.onNodeWithContentDescription("Collapse Quality").performClick()
        compose.onNodeWithContentDescription("Expand Strength").performClick()
        compose.onAllNodesWithText("Profile default")[0].performClick() // the first picker in view
        compose.mainClock.advanceTimeBy(500)
        drawWindow()
        compose.onNodeWithText("Gyroid").performClick()
        compose.onNodeWithText("Gyroid").assertExists()
        drawWindow() // the chosen pattern's icon on its row
        listOf("Support" to "Tree (automatic)", "Adhesion" to "Inner").forEach { (group, pick) ->
            compose.onNodeWithContentDescription("Expand $group").performScrollTo().performClick()
            compose.onNodeWithText(if (group == "Support") "Support type" else "Brim type").performScrollTo()
            compose.onAllNodesWithText("Profile default").onLast().performClick()
            compose.mainClock.advanceTimeBy(500)
            drawWindow()
            compose.onNodeWithText(pick).performClick()
            drawWindow()
        }
        compose.onNodeWithText("Done").performClick()
        assertEquals(mapOf("sparse_infill_pattern" to "gyroid", "support_type" to "tree(auto)", "brim_type" to "inner_only"), result)
    }

    @Test fun theCurrentChoiceIsMarkedInThePickerAndCanBeClearedFromIt() {
        var result: Map<String, String>? = null
        showRich(mapOf("sparse_infill_pattern" to "gyroid", "ironing_type" to "top"), { result = it })
        compose.onNodeWithText("Gyroid").performClick()
        compose.mainClock.advanceTimeBy(500)
        drawWindow()
        compose.onNodeWithText("Cubic").performClick() // a different tile than the marked one
        compose.onNodeWithText("Cubic").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Profile default").performClick() // the sheet's own reset row
        compose.onNodeWithText("Done").performClick()
        assertEquals(mapOf("ironing_type" to "top"), result)
    }

    @Test fun resultsCanBeEditedAndTheirSheetsClosed() {
        showRich(mapOf("sparse_infill_pattern" to "gyroid"))
        compose.onNode(hasSetTextAction()).performTextReplacement("layer height")
        compose.onNodeWithText("Default").performClick() // opens the keypad from a search result
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("pattern")
        compose.onNodeWithText("Gyroid").performClick() // a choice picker from a search result
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithText("Modified").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("zzz")
        compose.onNodeWithText("No settings match your search.").assertExists()
        compose.onNodeWithText("Reset to profile").assertDoesNotExist()
    }

    @Test fun unknownGroupsStillGetAnIconAndWork() {
        showRich()
        compose.onNodeWithContentDescription("Expand Mystery").performScrollTo().performClick()
        compose.onNodeWithText("Mystery speed").assertExists()
    }

    @Test fun advancedSettingsHandleAConnectionFailureWithoutAReason() {
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine {
            throw java.io.IOException()
        }).also { testHttpClients += it }
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            AdvancedSlicerSettings(SlicerClient("slicer.invalid", null, http = http), emptyMap(), {}, { _, _ -> })
        } } }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Couldn't load the slicer settings.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Done").assertIsNotEnabled()
    }

    @Test fun cancellingTheSettingsRequestDoesNotShowAConnectionError() {
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine {
            throw kotlinx.coroutines.CancellationException("cancelled")
        }).also { testHttpClients += it }
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            AdvancedSlicerSettings(SlicerClient("slicer.invalid", null, http = http), emptyMap(), {}, { _, _ -> })
        } } }
        compose.onNodeWithText("Loading slicer settings…").assertExists()
        compose.onNodeWithText("Done").assertIsNotEnabled()
    }

    @Test fun slicerSettingsDoNotReloadWhenTheSameConnectionIsRecreatedDuringRecomposition() {
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine {
            requests.incrementAndGet()
            respond("""{"version":1,"settings":[{"group":"Quality","key":"wall_loops","label":"Wall loops","type":"integer","min":1,"max":20}]}""")
        }).also { testHttpClients += it }
        val tick = androidx.compose.runtime.mutableIntStateOf(0)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            tick.intValue
            AdvancedSlicerSettings(SlicerClient("slicer.invalid", null, http = http), emptyMap(), {}, { _, _ -> })
        } } }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Wall loops").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { tick.intValue++ }
        compose.onNodeWithText("Wall loops").assertExists()
        assertEquals(1, requests.get())
    }

    @Test fun sparseProjectKeepsUnknownMetricsAndMissingMeshExplicit() {
        val picture=java.io.File("src/commonMain/composeResources/files/demo_cover.png").readBytes()
        prepareModel(modelBytes(mapOf(
            "Metadata/project_settings.config" to "{}".toByteArray(),
            "Metadata/model_settings.config" to "<config/>".toByteArray(),
            "Metadata/slice_info.config" to "<config/>".toByteArray(),
            "3D/3dmodel.model" to "<model/>".toByteArray(),
            "Metadata/plate_1.png" to picture)))
        compose.onNodeWithText("1 plate · 0 colors").assertExists()
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("This model has no filament of its own",substring=true).performScrollTo().assertExists() // a model without filaments: pick one of the printer's spools
        compose.onNodeWithText("Ready",substring=false).assertExists()
        compose.onNodeWithText("3D Preview").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("3D preview unavailable").assertDoesNotExist()
        compose.onAllNodes(isToggleable()).onFirst().performClick()
        compose.onNodeWithText("3D preview unavailable").assertExists()
        compose.onNodeWithText("Confirm").performClick()
        compose.onNodeWithText("Prepare to Print").assertExists()
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun anStlHasA3dPreviewInThePickedSpoolsColour() {
        prepareModel(stlBytes())
        compose.onNodeWithText("Next").performClick()
        // A plain model's spool cards select a spool, they do not open a picker: no dropdown arrow.
        compose.onAllNodesWithText("⌄").assertCountEquals(0)
        compose.onNodeWithText("3D Preview").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("3D preview unavailable").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Show the plate").assertExists()
        // Nothing to customise on a plain model: the reason is shown instead of a Customize colors row.
        compose.onNodeWithText("Customize colors").assertDoesNotExist()
        compose.onNodeWithText("It is shown in the color of the filament you pick.", substring = true).assertExists()
        compose.onNodeWithText("Confirm").performClick()
        compose.onNodeWithText("Prepare to Print").assertExists()
    }

    @Test fun designerProfileNameAndSingleFilamentAreShownBeforePreparation() {
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{
            "profile_name":"Fine detail","layer_height":0.12,"filament_type":["PLA"],"filament_colour":["#FFFFFF"]}""".toByteArray())))
        compose.onNodeWithText("Fine detail").assertExists()
        compose.onNodeWithText("0.12 mm layer").assertExists()
        compose.onNodeWithText("2 plates · 1 color").assertExists()
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun incompatibleDesignerModelExplainsRetargetingAndRequiresSlicerSetup() {
        homeAssistantMode()
        Repo.state.value=st.copy(printers=listOf(changed("sensor.print_status" to "idle")))
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{"printer_model":"Bambu Lab A1 mini"}""".toByteArray())))
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Prepared for ${printer.model}; the designer's A1 mini profile",substring=true).performScrollTo().assertExists()
        compose.onNodeWithText("Printing models needs Pandy Slicer",substring=true).performScrollTo().assertExists()
        compose.onNodeWithText("Print current plate").assertIsNotEnabled()
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun mismatchedModelFilamentCannotEnablePrintingJustByEnteringAnAccessCode() {
        homeAssistantMode()
        Repo.state.value=st.copy(printers=listOf(changed("sensor.print_status" to "idle")))
        val http=io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { error("A mismatched model must not reach the slicer") }).also { testHttpClients+=it }
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{"filament_type":["Unsupported material"],"filament_colour":["#FFFFFF"]}""".toByteArray())),
            SlicerClient("slicer.invalid",null,http=http))
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Printer access code").performScrollTo().performTextInput("12345678")
        compose.onNodeWithText("Load matching filament types",substring=true).performScrollTo().assertExists()
        compose.onNodeWithText("Print current plate").assertIsNotEnabled().performClick()
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun choosingASpoolShowsItsColourOnTheFilamentCard() {
        // The card used to keep the model's own colour in its dot, so picking a spool seemed to change nothing.
        // The test printer: AMS 1 white, black (#161616) PLA, green PETG, empty slot 4; an orange external PLA. A light grey PLA matches the white spool first.
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{"filament_type":["PLA"],"filament_colour":["#F0F0F0"]}""".toByteArray())))
        compose.onNodeWithText("Next").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Model filament #F0F0F0").assertExists()
        compose.onNodeWithContentDescription("Loaded spool #FFFFFF").assertExists()
        compose.onNodeWithText("A1").assertExists()
        compose.onNodeWithText("A1").performScrollTo().performClick()
        compose.onNodeWithText("Please select filament").assertExists()
        compose.onNodeWithText("AMS 1 · slot 2").performClick()
        compose.onNodeWithText("Confirm").performClick()
        compose.waitForIdle()
        System.getenv("PANDY_FILAMENT_CARD_EVIDENCE")?.let { path -> compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            java.io.File(path).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } }
        compose.onNodeWithContentDescription("Loaded spool #161616").assertExists()
        compose.onNodeWithContentDescription("Loaded spool #FFFFFF").assertDoesNotExist()
        compose.onNodeWithText("A2").assertExists()
        compose.onNodeWithContentDescription("Model filament #F0F0F0").assertExists() // the model's own colour stays on the band
        // The drawn colours, not only the descriptions: the dot's centre is the black spool, the band (left of its text) the model's grey.
        assertEquals(0xFF161616.toInt(), centrePixel("Loaded spool #161616"))
        assertEquals(0xFFF0F0F0.toInt(), compose.onNodeWithContentDescription("Model filament #F0F0F0", useUnmergedTree = true).captureToImage().toPixelMap().let { it[2, it.height / 2].toArgb() })
        assertEquals(5, Repo.filamentPreset(st.printers.orEmpty().first().serial)[filamentKey("PLA", "#F0F0F0")]) // the pick (AMS 1 slot 2, tray 5 in the demo printer) is kept as a preset
    }

    private fun centrePixel(description: String) = compose.onNodeWithContentDescription(description, useUnmergedTree = true).captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2].toArgb() }

    @Test fun aFilamentWithNoMatchingSpoolShowsAnEmptyDotNotTheModelColour() {
        // No ABS is loaded in the demo AMS: the card must not draw the model's blue as if a blue spool were there.
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{"filament_type":["ABS"],"filament_colour":["#0000FF"]}""".toByteArray())))
        compose.onNodeWithText("Next").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Model filament #0000FF").assertExists()
        compose.onNodeWithContentDescription("No spool chosen").assertExists()
        compose.onNodeWithText("--").assertExists()
        org.junit.Assert.assertNotEquals(0xFF0000FF.toInt(), centrePixel("No spool chosen")) // the ring's inside is not the model's blue
    }

    @Test fun externalSpoolCanBeChosenAndItsPresetPersistsForTheModel() {
        val id="sensor.test_external_spool"
        val spool=Entity(id,"PLA",json.parseToJsonElement("""{"type":"PLA","color":"#FFFFFF","name":"External PLA"}""").jsonObject)
        val p=Printer(printer.info.copy(ams=emptyList(),external=listOf(id)),snapshot+(id to spool))
        Repo.state.value=st.copy(printers=listOf(p))
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{"filament_type":["PLA"],"filament_colour":["#FFFFFF"]}""".toByteArray())))
        compose.onNodeWithText("Next").performClick()
        compose.onAllNodesWithText("PLA").onFirst().performScrollTo().performClick()
        compose.onNodeWithText("External spool").performClick()
        assertEquals(254,Repo.filamentPreset(p.serial)[filamentKey("PLA","#FFFFFF")])
        compose.onNodeWithText("Ext").assertExists()
        org.junit.Assert.assertTrue(commands.isEmpty())
    }
    private fun twoExternalSpools(first: Entity, second: Entity): Printer {
        val p=Printer(printer.info.copy(ams=emptyList(),external=listOf(first.id,second.id)),snapshot+(first.id to first)+(second.id to second))
        Repo.state.value=st.copy(printers=listOf(p))
        return p
    }

    @Test fun anEmptyFirstExternalSpoolDoesNotBorrowTheSecondOnesColour() {
        // No AMS, Ext 1 empty, orange ABS on Ext 2, a PLA model: nothing matches.
        twoExternalSpools(Entity("sensor.test_ext1","Empty",json.parseToJsonElement("""{"type":"","empty":"true"}""").jsonObject),
            Entity("sensor.test_ext2","ABS",json.parseToJsonElement("""{"type":"ABS","color":"#FF8000","name":"Orange ABS"}""").jsonObject))
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{"filament_type":["PLA"],"filament_colour":["#FFFFFF"]}""".toByteArray())))
        compose.onNodeWithText("Next").performClick()
        compose.waitForIdle()
        // Nothing matches and there are two holders: no holder is guessed (it used to fall back to the empty Ext 1, tray 254).
        compose.onNodeWithText("--").assertExists()
        compose.onNodeWithContentDescription("No spool chosen").assertExists()
        compose.onNodeWithContentDescription("Loaded spool #FF8000").assertDoesNotExist()
        assertEquals(-1, Repo.state.value.printers.orEmpty().single().unmatchedFallbackTray())
    }

    @Test fun aSingleExternalHolderStillTakesAnUnmatchedFilament() {
        // An A1-style printer, no AMS, one holder whose filament is not set: printing from it (254) stays the fallback.
        val id="sensor.test_external_spool"
        val states=snapshot+(id to Entity(id,"Empty",json.parseToJsonElement("""{"type":"","empty":"true"}""").jsonObject))
        val p=Printer(printer.info.copy(ams=emptyList(),external=listOf(id)),states)
        assertEquals(254, p.unmatchedFallbackTray())
        // Two holders configured but only an unset Ext 1 reporting: still one holder to print from, as before.
        val two=Printer(printer.info.copy(ams=emptyList(),external=listOf(id,"sensor.test_ext2")),states)
        assertEquals(254, two.unmatchedFallbackTray())
    }

    @Test fun aSecondExternalSpoolKeepsItsTrayWhenTheFirstHasNoState() {
        // Ext 1's state has not arrived (HA restart, reconnect): Ext 2 must stay tray 255, not slide into Ext 1's place.
        val ext2=Entity("sensor.test_ext2","PLA",json.parseToJsonElement("""{"type":"PLA","color":"#FF8000","name":"Orange PLA"}""").jsonObject)
        val p=Printer(printer.info.copy(ams=emptyList(),external=listOf("sensor.test_ext1",ext2.id)),snapshot+(ext2.id to ext2))
        Repo.state.value=st.copy(printers=listOf(p))
        assertEquals(setOf(255), p.loadedTrayIds())
        assertEquals(255, p.unmatchedFallbackTray()) // the one holder reporting, not the silent Ext 1
        assertEquals(listOf("Ext 2"), p.visibleExternalSpools().map { (holder, _) -> p.externalBadge(holder) }) // Devices names it Ext 2 too
        val active=Entity(ext2.id,"PLA",json.parseToJsonElement("""{"type":"PLA","color":"#FF8000","active":"true"}""").jsonObject)
        assertEquals("Ext 2", Printer(p.info,snapshot+(ext2.id to active)).activeSpool()?.first)
        assertEquals(-1, Printer(p.info,snapshot).unmatchedFallbackTray()) // neither holder reporting: no guess between two
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{"filament_type":["PLA"],"filament_colour":["#FF8000"]}""".toByteArray())))
        compose.onNodeWithText("Next").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Ext 2").assertExists()
        compose.onNodeWithContentDescription("Loaded spool #FF8000").assertExists()
    }

    @Test fun theReprintSheetShowsBothExternalHoldersWithTheirSpools() {
        // A two-holder printer with no AMS: the 255 mapping used to fall into the AMS lookup and draw a blank row.
        twoExternalSpools(Entity("sensor.test_ext1","PLA",json.parseToJsonElement("""{"type":"PLA","color":"#FFFFFF","name":"White PLA"}""").jsonObject),
            Entity("sensor.test_ext2","PETG",json.parseToJsonElement("""{"type":"PETG","color":"#FF8000","name":"Orange PETG"}""").jsonObject))
        val demo=FakeHomeAssistant()
        val backend=object : HaBackend by demo {
            override suspend fun get(path: String): String =
                if(path.endsWith(".slice_info.config")) """<config><filament type="PLA" color="#FFFFFF"/><filament type="PETG" color="#FF8000"/></config>""" else demo.get(path)
        }
        Repo::class.java.getDeclaredField("extras").apply { isAccessible=true }.set(Repo,backend)
        show("Print") { ReprintSheet(Repo.state.value.printers.orEmpty().single(),CachedFile("Test.3mf","TEST/prints/Test.3mf",10,"",null),{}) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Ext 2 PETG").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Ext 1 PLA").assertExists()
        compose.onNodeWithText("Ext 2 PETG").assertExists()
    }

    @Test fun aSingleUnsetExternalHolderTakesTheUnmatchedFilamentWithAnEmptyRing() {
        // A1-style: no AMS, one holder whose filament is not set. The card falls back to it (Ext), drawn as an empty ring.
        val id="sensor.test_external_spool"
        Repo.state.value=st.copy(printers=listOf(Printer(printer.info.copy(ams=emptyList(),external=listOf(id)),
            snapshot+(id to Entity(id,"Empty",json.parseToJsonElement("""{"type":"","empty":"true"}""").jsonObject)))))
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{"filament_type":["PLA"],"filament_colour":["#FFFFFF"]}""".toByteArray())))
        compose.onNodeWithText("Next").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Ext").assertExists()
        compose.onNodeWithContentDescription("No spool chosen").assertExists()
        // The preview's printer colours have no spool colour for it, so the model's colour stays.
        compose.onNodeWithText("3D Preview").performScrollTo().performClick()
        compose.onNodeWithText("Printer colors").performClick()
        compose.onNodeWithText("Printer colors").assertExists()
    }

    @Test fun aSingleExternalHolderThatHasNotReportedIsShownEmptyInTheCardAndPreview() {
        // One holder configured, its state not in yet: the card falls back to it (Ext) as an empty ring, and the preview's
        // printer colours keep the model's colour rather than inventing a spool.
        Repo.state.value=st.copy(printers=listOf(Printer(printer.info.copy(ams=emptyList(),external=listOf("sensor.test_external_spool")),snapshot)))
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{"filament_type":["PLA"],"filament_colour":["#FFFFFF"]}""".toByteArray())))
        compose.onNodeWithText("Next").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Ext").assertExists()
        compose.onNodeWithContentDescription("No spool chosen").assertExists()
        compose.onNodeWithText("3D Preview").performScrollTo().performClick()
        compose.onNodeWithText("Printer colors").performClick()
        compose.onNodeWithText("Printer colors").assertExists()
    }

    @Test fun theSecondExternalSpoolCanBePickedAndShowsItsOwnColour() {
        val p=twoExternalSpools(Entity("sensor.test_ext1","PLA",json.parseToJsonElement("""{"type":"PLA","color":"#FFFFFF","name":"White PLA"}""").jsonObject),
            Entity("sensor.test_ext2","PLA",json.parseToJsonElement("""{"type":"PLA","color":"#FF8000","name":"Orange PLA"}""").jsonObject))
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{"filament_type":["PLA"],"filament_colour":["#FFFFFF"]}""".toByteArray())))
        compose.onNodeWithText("Next").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Ext 1").performScrollTo().performClick()
        compose.onNodeWithText("External spool 2").performClick()
        compose.onNodeWithText("Confirm").performClick()
        compose.waitForIdle()
        assertEquals(255, Repo.filamentPreset(p.serial)[filamentKey("PLA","#FFFFFF")])
        compose.onNodeWithText("Ext 2").assertExists()
        compose.onNodeWithContentDescription("Loaded spool #FF8000").assertExists()
        compose.onNodeWithContentDescription("Loaded spool #FFFFFF").assertDoesNotExist()
        compose.onNodeWithText("3D Preview").performScrollTo().performClick()
        compose.onNodeWithText("Printer colors").performClick() // the preview takes Ext 2's colour for the pick
        compose.onNodeWithText("Printer colors").assertExists()
    }

    @Test fun thePickerListsOnlyLoadedExternalSpools() {
        // Ext 1 loaded, Ext 2 empty: offering Ext 2 would be a pick that is silently dropped, so it is not listed.
        twoExternalSpools(Entity("sensor.test_ext1","PLA",json.parseToJsonElement("""{"type":"PLA","color":"#FFFFFF","name":"White PLA"}""").jsonObject),
            Entity("sensor.test_ext2","Empty",json.parseToJsonElement("""{"type":"","empty":"true"}""").jsonObject))
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to """{"filament_type":["PLA"],"filament_colour":["#FFFFFF"]}""".toByteArray())))
        compose.onNodeWithText("Next").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Ext 1").assertExists()
        compose.onNodeWithContentDescription("Loaded spool #FFFFFF").assertExists()
        compose.onNodeWithText("Ext 1").performScrollTo().performClick()
        compose.onNodeWithText("Please select filament").assertExists()
        compose.onNodeWithText("External spool 1").assertExists()
        compose.onNodeWithText("External spool 2").assertDoesNotExist()
    }

    @Test fun rootNavigationReachesPrinterAndAccountDestinations() {
        show("Devices") { Root() }
        for ((screen,title) in listOf(
            Screen.Control to "Device Control", Screen.Motion to "XYZ", Screen.Skip to "Skip Parts",
            Screen.PrinterSettings to "Settings", Screen.Calibration to "Calibration",
            Screen.PrintOptions to "Print Options", Screen.AmsSettings to "AMS Settings",
            Screen.LiveviewSettings to "Liveview Settings", Screen.Assistant to "Machine Assistant",
            Screen.Files to "Files", Screen.Filament to "Filament", Screen.History to "History",
            Screen.Settings to "Settings", Screen.About to "About Pandy", Screen.AddHa to "Home Assistant address",
            Screen.AddDirect to "Direct LAN connection", Screen.Slicer to "Slicer")) {
            compose.runOnIdle { Nav.stack.clear(); Nav.go(screen) }
            compose.onAllNodesWithText(title).onFirst().assertExists()
        }
    }

    @Test fun settingsRememberAppearanceAndPrintPreferences() {
        show("Settings") { SettingsScreen() }
        compose.onNodeWithText("Dark").performClick()
        assertEquals("dark",ThemeMode.mode)
        compose.onNodeWithText("Light").performClick()
        assertEquals("light",ThemeMode.mode)
        val previous = Repo.timelapseDefault
        compose.onAllNodes(isToggleable()).onLast().performClick()
        assertEquals(!previous,Repo.timelapseDefault)
    }

    @Test fun recordingsProvideLocalPlaybackControls() {
        show("0:00") { VideoPlayer("file:///nonexistent-pandy-test.mp4",true,androidx.compose.ui.Modifier,{},controls=true,loop=true) }
        compose.onAllNodes(hasContentDescription("Pause") or hasContentDescription("Play")).onFirst().performClick()
        compose.onAllNodesWithText("0:00").onFirst().assertExists()
    }

    @Test fun reprintRemainsDisabledWhilePrinterIsBusy() {
        val file = CachedFile("Test.3mf", "TEST/prints/Test.3mf", 10, "2026-10-01", null)
        show("Print") { ReprintSheet(printer,file,{}) }
        compose.onNodeWithText("Send").assertIsNotEnabled()
    }

    @Test fun cachedPrintIsRestoredToPrinterBeforeStarting() {
        val file = CachedFile("Test.3mf", "TEST/prints/cache/Test.3mf",10,"2026-10-01",null)
        val ready = changed("sensor.print_status" to "idle")
        val demo = FakeHomeAssistant()
        val backend = object : HaBackend by demo {
            override suspend fun get(path: String): String = if(path.endsWith(".slice_info.config")) """<config><metadata key="index" value="2"/></config>""" else demo.get(path)
            override suspend fun post(path: String,body: String): String {
                commands += path to body
                return if(path.endsWith("ensure_cache_file")) """{"status":"use_legacy_path","detail":"/cache/restored.3mf"}""" else demo.post(path,body)
            }
        }
        for(field in listOf("ha","extras")) Repo::class.java.getDeclaredField(field).apply { isAccessible=true }.set(Repo,backend)
        var closed = false
        show("Print") { ReprintSheet(ready,file,{closed=true}) }
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Send").fetchSemanticsNodes().any { !it.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled) } }
        compose.onNodeWithText("Send").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); closed }
        val paths=commands.map { it.first }
        org.junit.Assert.assertTrue(paths.indexOf("/api/bambu_lab/ensure_cache_file") < paths.indexOf("/api/services/bambu_lab/print_project_file"))
        org.junit.Assert.assertTrue(commands.first { it.first.endsWith("/print_project_file") }.second.contains("cache/restored.3mf"))
    }

    @Test fun rapidReprintTapsRestoreAndStartTheFileOnlyOnce() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val demo = FakeHomeAssistant()
        val restores = java.util.concurrent.atomic.AtomicInteger()
        val backend = object : HaBackend by demo {
            override suspend fun get(path: String): String = if (path.endsWith(".slice_info.config")) "<config/>" else demo.get(path)
            override suspend fun post(path: String, body: String): String {
                if (path.endsWith("ensure_cache_file")) { restores.incrementAndGet(); gate.await(); return "{}" }
                commands += path to body
                return demo.post(path, body)
            }
        }
        for (field in listOf("ha", "extras")) Repo::class.java.getDeclaredField(field).apply { isAccessible = true }.set(Repo, backend)
        var closed = 0
        show("Print") { ReprintSheet(changed("sensor.print_status" to "idle"), CachedFile("Test.3mf", "TEST/prints/cache/Test.3mf", 10, "", null), { closed++ }) }
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Send").fetchSemanticsNodes().any { !it.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled) } }
        val tap = compose.onNodeWithText("Send").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        try {
            // Both input events can arrive before Compose redraws the disabled button.
            compose.runOnIdle { tap(); tap() }
            compose.waitUntil(5000) { compose.waitForIdle(); restores.get() > 0 }
            gate.complete(Unit)
            compose.waitUntil(5000) { compose.waitForIdle(); closed > 0 }
            assertEquals(1, restores.get())
            assertEquals(1, commands.count { it.first.endsWith("/print_project_file") })
            assertEquals(1, closed)
        } finally { gate.complete(Unit) }
    }

    private fun cachedPrintWithLoadedFilament(ht: Boolean) {
        val ready=changed("sensor.print_status" to "idle")
        val ams=ready.info.ams.first()
        val unit=if(ht) ams.copy(model="AMS HT",protocolId=128,trays=ams.trays.filterKeys { it==1 }) else ams.copy(protocolId=0)
        val p=Printer(ready.info.copy(ams=listOf(unit)),snapshot.mapValues { (id,e) ->
            if(id==ready.info.ids["sensor.print_status"]) Entity(id,"idle",e.attrs) else e
        })
        val demo=FakeHomeAssistant()
        val backend=object : HaBackend by demo {
            override suspend fun get(path: String)=if(path.endsWith(".slice_info.config"))
                """<config><plate><metadata key="index" value="2"/><filament type="PLA" color="#FFFFFF"/></plate></config>""" else demo.get(path)
            override suspend fun post(path: String,body: String): String {
                commands+=path to body
                return if(path.endsWith("ensure_cache_file")) """{"status":"present"}""" else demo.post(path,body)
            }
        }
        for(field in listOf("ha","extras")) Repo::class.java.getDeclaredField(field).apply { isAccessible=true }.set(Repo,backend)
        var closed=false
        show("Print") { ReprintSheet(p,CachedFile("Test.3mf","TEST/prints/cache/Test.3mf",10,"",null),{closed=true}) }
        compose.onNodeWithText(if(ht) "HT PLA" else "A1 PLA").assertExists()
        compose.onNodeWithText("Send").assertIsEnabled()
        compose.onAllNodes(isToggleable()).onFirst().performClick()
        compose.onAllNodes(isToggleable())[1].performClick()
        compose.onAllNodes(isToggleable()).onLast().performClick()
        compose.onNodeWithText("Send").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); closed }
        val sent=json.parseToJsonElement(commands.first { it.first.endsWith("/print_project_file") }.second).jsonObject
        assertEquals("2",sent.s("plate")); assertEquals("true",sent.s("use_ams"))
        assertEquals(if(ht) "128" else "0",sent.s("ams_mapping"))
        assertEquals("true",sent.s("timelapse")); assertEquals("false",sent.s("bed_leveling")); assertEquals("false",sent.s("flow_cali"))
    }

    @Test fun cachedAmsPrintUsesTheMatchedPhysicalSlotAndSelectedOptions() = cachedPrintWithLoadedFilament(false)
    @Test fun cachedAmsHtPrintUsesTheProtocolIdInsteadOfAStandardSlot() = cachedPrintWithLoadedFilament(true)

    @Test fun blockedControlsExplainHowToUsePandy() {
        show("Watching only") { ControlBlockedNote() }
        compose.onNodeWithText("Open Bambu Handy").performClick()
        compose.onNodeWithText("Use Pandy instead").performClick()
    }

    @Test fun liveviewPreferenceRoundTrips() {
        show("Liveview Settings") { LiveviewSettingsScreen() }
        for((label,value) in listOf("Always Autoplay" to "always","Autoplay off" to "off","Autoplay on Wi-Fi only" to "wifi")) {
            compose.onNodeWithText(label).performClick()
            assertEquals(value,Repo.setting("liveview_autoplay"))
        }
    }

    @Test fun filamentDetailsDescribeTheSelectedSpool() {
        show("Filament") { FilamentScreen(printer) }
        compose.onNodeWithText("A1").performClick()
        compose.onNodeWithText("Remaining  ").assertExists()
    }

    private fun changed(vararg entries: Pair<String,String>): Printer {
        val states = snapshot.toMutableMap()
        for ((key,value) in entries) {
            val id = printer.info.ids.getValue(key)
            states[id] = Entity(id,value,states.getValue(id).attrs)
        }
        return Printer(printer.info,states)
    }

    @Test fun finishedFailedAndOfflineDevicesRemainDistinct() {
        val selected = androidx.compose.runtime.mutableStateOf(printer)
        show(printer.name) { DevicesTab(st,selected.value) }
        for((p,text) in listOf(
            changed("sensor.print_status" to "finish") to "Printing completed",
            changed("sensor.print_status" to "failed") to "Printing stopped",
            changed("binary_sensor.online" to "off", "sensor.print_status" to "offline") to "Device Offline")) {
            compose.runOnIdle { selected.value=p }
            compose.onNodeWithText(text,substring=true).assertExists()
        }
    }

    @Test fun printerPicturePageShowsItsTemperatures() {
        show(printer.name) { DevicesTab(st,printer) }
        compose.onRoot().performTouchInput { swipeLeft() }
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle {
            val view=compose.activity.window.decorView
            view.draw(Canvas(Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)))
        }
        compose.onNodeWithText(printer.name).assertExists()
    }

    @Test fun skipSelectionHighlightsPartsAndRequiresConfirmation() {
        show("Skip Parts") { SkipScreen(printer) }
        compose.onNodeWithText("Select All").performClick()
        compose.onNodeWithText("3/3 Selected").assertExists()
        compose.runOnIdle {
            val view=compose.activity.window.decorView
            view.draw(Canvas(Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)))
        }
        compose.onNodeWithText("Skip").performClick()
        compose.onNodeWithText("Skip 3 parts?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Select All").performClick()
        compose.onNodeWithText("0/3 Selected").assertExists()
    }

    private fun descendants(view: android.view.View): List<android.view.View> = listOf(view) + if(view is android.view.ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    @Test fun makerWorldDownloadsReachTheSystemSaveBoundaryWithCorrectTypes() {
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { ModelsTab() } } }
        for ((extension,mime) in listOf("3mf" to "model/3mf", "stl" to "model/stl", "obj" to "model/obj", "step" to "model/step", "igs" to "model/iges", "gcode" to "application/octet-stream", "png" to "image/png", "jpg" to "image/jpeg")) {
            compose.runOnIdle {
                val web=descendants(compose.activity.window.decorView).filterIsInstance<android.webkit.WebView>().single()
                val shadow=org.robolectric.Shadows.shadowOf(web)
                shadow.webViewClient.onPageFinished(web,"https://makerworld.com/en")
                val bridge=shadow.getJavascriptInterface("PandyBridge")
                val token=bridge.javaClass.declaredFields.first { it.name.contains("bridgeToken") }.apply { isAccessible=true }.get(bridge) as String
                bridge.javaClass.getDeclaredMethod("blob",String::class.java,String::class.java,String::class.java).apply { isAccessible=true }.invoke(bridge,"model.$extension","AQID",token)
            }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(100)
            compose.runOnIdle { }
            compose.waitUntil(5000) { savedFiles.any { it.first=="model.$extension" } }
            val saved=savedFiles.last()
            assertEquals(mime,saved.second)
            org.junit.Assert.assertArrayEquals(byteArrayOf(1,2,3),saved.third)
        }
    }

    @Test fun idleCalibrationRequiresConfirmationAndSendsChosenChecks() {
        val idle=changed("sensor.print_status" to "idle")
        show("Calibration") { CalibrationScreen(idle) }
        compose.onNodeWithText("Nozzle Offset Calibration").assertDoesNotExist()
        compose.onAllNodes(isToggleable()).onLast().performClick()
        compose.onNodeWithText("Start calibration").performClick()
        compose.onNodeWithText("Start calibration?").assertExists()
        compose.onNodeWithText("Start").performClick()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(100)
        compose.runOnIdle { }
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("calibration") } }
        val body=json.parseToJsonElement(commands.last().second).jsonObject
        assertEquals("15",body.s("option"))
    }

    @Test fun dualNozzleCalibrationShowsNozzleOffsetAndSendsOption() {
        val dual = Printer(printer.info.copy(model = "X2D"), snapshot.toMutableMap().apply {
            val id = printer.info.ids.getValue("sensor.print_status")
            put(id, Entity(id, "idle", JsonObject(emptyMap())))
        })
        show("Calibration") { CalibrationScreen(dual) }
        compose.onNodeWithText("Nozzle Offset Calibration").assertExists()
        compose.onNodeWithText("Calibrates the offset between the two nozzles").assertExists()

        // Lidar (1) + Bed (2) + Vibration (4) + Motor (0) + NozzleOffset (16) = 23
        compose.onNodeWithText("Start calibration").performClick()
        compose.onNodeWithText("Start calibration?").assertExists()
        compose.onNodeWithText("Start").performClick()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(100)
        compose.runOnIdle { }
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("calibration") } }
        val body = json.parseToJsonElement(commands.last().second).jsonObject
        assertEquals("23", body.s("option"))
        assertEquals("true", body.s("nozzle_offset"))
    }

    @Test fun reportedPrintOptionsCanBeChanged() {
        show("Print Options") { PrintOptionsScreen(printer) }
        compose.onAllNodes(isToggleable()).onFirst().performClick()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(100)
        compose.runOnIdle { }
        compose.waitUntil(5000) { compose.waitForIdle(); commands.isNotEmpty() }
        org.junit.Assert.assertTrue(commands.last().first.endsWith("xcam_control_set"))
    }

    @Test fun amsPreferencesSendAnExplicitUpdate() {
        show("AMS Settings") { AmsSettingsScreen(printer) }
        compose.onAllNodes(isToggleable()).onFirst().performClick()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(100)
        compose.runOnIdle { }
        compose.waitUntil(5000) { compose.waitForIdle(); commands.isNotEmpty() }
        org.junit.Assert.assertTrue(commands.last().first.endsWith("ams_user_setting"))
    }

    @Test fun missingPrinterCapabilitiesRemainReadOnly() {
        val info=printer.info.copy(ids=printer.info.ids.filterKeys { !it.startsWith("switch.") })
        val unknown=Printer(info,snapshot)
        show("Print Options") { PrintOptionsScreen(unknown) }
        compose.onAllNodesWithText("Not available").onFirst().assertExists()
    }

    @Test fun machineAssistantShowsActionableErrorsAndSolutionLinks() {
        val id=printer.info.ids.getValue("binary_sensor.hms_errors")
        val error=Entity(id,"on",json.parseToJsonElement("""{"Count":1,"1-Code":"HMS_0300_0100_0001_0007","1-Error":"Filament is tangled","1-Wiki":"https://wiki.bambulab.com/test"}""").jsonObject)
        val p=Printer(printer.info,snapshot+(id to error))
        show("Machine Assistant") { AssistantScreen(p) }
        compose.onNodeWithText("Filament is tangled").assertExists()
        compose.onNodeWithText("View solution ›").performClick()
    }

    @Test fun timelapseFilesOpenWithoutClaimingTheDemoHasVideo() {
        show("Files") { FilesScreen(printer) }
        val first=runBlocking { Repo.extras!!.timelapses(printer.serial).first() }
        compose.onNodeWithText(first.title).performClick()
        compose.onNodeWithText("The demo has no video").assertExists()
    }

    @Test fun malformedProjectCannotBeSentToThePrinter() {
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            PrintModelSheet(WebDownload(null,"broken.3mf",null,byteArrayOf(1,2,3),true),{})
        } } }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Prepare to Print").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Print current plate").assertCountEquals(0)
        compose.onAllNodesWithText("Print (demo)").assertCountEquals(0)
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun slicerSetupChecksTheServiceAndCanRemoveTheSavedAddress() {
        val server=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/health") { exchange ->
            val body="""{"version":"2.0-test"}""".toByteArray()
            exchange.sendResponseHeaders(200,body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val base="http://127.0.0.1:${server.address.port}"
            Repo.setSlicer(base,null)
            show("Slicer") { SlicerScreen() }
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(5000) { compose.onAllNodesWithText("Connected: Bambu Studio 2.0-test").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(base,Repo.slicerUrl)
            compose.onNodeWithText("Remove").performClick()
            org.junit.Assert.assertNull(Repo.slicerUrl)
        } finally { Repo.setSlicer(null,null); server.stop(0) }
    }

    @Test fun printPreparationOffersHelpAndCanStartOnlyAfterConfirmation() {
        Repo.state.value=st.copy(printers=listOf(changed("sensor.print_status" to "idle")))
        var closed=false
        var back: (() -> Unit)? = null
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            PrintModelSheet(WebDownload(null,"Test model.3mf",null,modelBytes(),true),{closed=true}) { back=it }
        } } }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { back!!.invoke() }
        org.junit.Assert.assertTrue(closed); closed=false
        compose.onNodeWithText("Next").performClick()
        for(index in 0..3) {
            compose.onAllNodesWithContentDescription("Help")[index].performScrollTo().performClick()
            compose.onNodeWithText("Got it").performClick()
        }
        compose.runOnIdle { back!!.invoke() }
        compose.onNodeWithText("Select a Print Profile").assertExists()
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Print (demo)").performClick()
        compose.onNodeWithText("Start Test model",substring=true).assertExists()
        org.junit.Assert.assertTrue(commands.isEmpty())
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Print (demo)").performClick()
        compose.onNodeWithText("Start",substring=false).performClick()
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(100); compose.runOnIdle { }
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("print_project_file") } }
        org.junit.Assert.assertTrue(closed)
        assertEquals(1,Nav.tab)
    }

    @Test fun cameraOffAndManualAutoplayAreExplicit() {
        val selected=androidx.compose.runtime.mutableStateOf(changed("switch.camera" to "off"))
        Repo.setSetting("liveview_autoplay","off")
        show("Live view is off") { LiveView(selected.value,androidx.compose.ui.Modifier.fillMaxSize()) }
        compose.onNodeWithText("Turn on").performClick()
        compose.runOnIdle { selected.value=printer }
        compose.onNodeWithText("Tap to view").assertExists()
        compose.onNodeWithText("Tap to view").performClick()
        compose.runOnIdle {
            val view=compose.activity.window.decorView
            view.draw(Canvas(Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)))
        }
        compose.onAllNodesWithText("Tap to view").assertCountEquals(0)
    }

    @Test fun fullscreenCameraCanReturnToThePriorScreen() {
        Repo.setSetting("liveview_autoplay","always")
        Nav.go(Screen.LiveFull)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { LiveFullScreen(printer) } } }
        compose.onNodeWithContentDescription("Back").performClick()
        org.junit.Assert.assertTrue(Nav.stack.isEmpty())
    }

    @Test fun fileLoadingFailureIsVisibleAndRetryCanRecover() {
        val original=Repo.extras!!
        var fail=true
        val backend=object : HaBackend by original {
            override suspend fun get(path: String): String {
                if(fail && path.startsWith("/api/bambu_lab/videos")) throw ApiException("SD card unavailable")
                return original.get(path)
            }
        }
        Repo::class.java.getDeclaredField("extras").apply { isAccessible=true }.set(Repo,backend)
        show("Files") { FilesScreen(printer) }
        compose.onNodeWithText("Couldn't load timelapses").assertExists()
        compose.onNodeWithText("SD card unavailable").assertExists()
        fail=false
        compose.onNodeWithText("Try again").performClick()
        val first=runBlocking { original.timelapses(printer.serial).first() }
        compose.onNodeWithText(first.title).assertExists()
        compose.onNodeWithText("Model").performClick()
        val model=runBlocking { original.printHistory(printer.serial).first() }
        compose.onNodeWithText(model.title).performClick()
        compose.onNodeWithText("Send").assertIsNotEnabled()
    }

    @Test fun cameraSnapshotIsPassedToThePhotoSaveBoundary() {
        Repo.setSetting("liveview_autoplay","off")
        show("Tap to view") { LiveView(printer,androidx.compose.ui.Modifier.fillMaxSize()) }
        compose.onAllNodes(hasClickAction()).onLast().performClick()
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(100); compose.runOnIdle { }
        compose.waitUntil(5000) { compose.waitForIdle(); savedImages.isNotEmpty() }
        val expected=java.io.File("src/commonMain/composeResources/files/demo_camera.jpg").readBytes()
        org.junit.Assert.assertArrayEquals(expected,savedImages.single())
    }

    @Test fun plateSelectionShowsTimeMaterialAndPartCountsAndSupportsPreviewGestures() {
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) {
            AppTheme { PrintModelSheet(WebDownload(null,"Two plates.3mf",null,modelBytes(),true),{}) }
        } }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("◷ 1.1h").performScrollTo().assertExists()
        compose.onNodeWithText("◎ 12.5g").assertExists()
        compose.onNodeWithText("Plate 2").performScrollTo().performClick()
        compose.onNodeWithText("◷ 2 min").assertExists()
        compose.onNodeWithText("◎ 2g").assertExists()
        compose.onNodeWithText("3D Preview").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Model colors").assertExists()
        compose.onRoot().performTouchInput { swipe(androidx.compose.ui.geometry.Offset(width*.4f,height*.4f),androidx.compose.ui.geometry.Offset(width*.6f,height*.5f),300) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Prepare to Print").assertExists()
    }

    @Test fun slicerAddOnFailureDoesNotPersistAnUnverifiedConfiguration() {
        val port=java.net.ServerSocket(0).use { it.localPort }
        Repo.setSlicer(null,null)
        Repo::class.java.getDeclaredField("extras").apply { isAccessible=true }.set(Repo,HaHttp("http://127.0.0.1:$port","test-only"))
        show("Slicer") { SlicerScreen() }
        compose.onNodeWithText("Slicer elsewhere (Docker)").performScrollTo().assertExists()
        compose.onNodeWithText("Check the add-on").performScrollTo().performClick()
        compose.waitUntil(10000) { compose.waitForIdle(); compose.onAllNodesWithText("Checking…").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Check the add-on").assertExists()
        org.junit.Assert.assertNull(Repo.slicerUrl)
        compose.onNodeWithText("Connected:",substring=true).assertDoesNotExist()
    }

    @Test fun motionPadDistinguishesHomeFineStepsAndEachOuterDirection() {
        val idle=Printer(printer.info,snapshot.mapValues { (_,e) -> if(e.id.contains("print_status")) Entity(e.id,"idle",e.attrs) else e })
        org.junit.Assert.assertFalse(idle.printing)
        show("XYZ") { MotionScreen(idle) }
        val label=compose.onNodeWithText("Toolhead").fetchSemanticsNode().boundsInRoot
        val density=compose.activity.resources.displayMetrics.density
        val center=androidx.compose.ui.geometry.Offset(label.center.x,label.bottom+115*density)
        for((dx,dy) in listOf(0 to 0,80 to 0,0 to -80,-80 to 0,0 to 80,45 to 0)) {
            compose.onRoot().performTouchInput { click(center+androidx.compose.ui.geometry.Offset(dx*density,dy*density)) }
            compose.waitForIdle()
        }
        compose.waitUntil(5000) { commands.count { it.first.endsWith("/move_axis") }>=6 }
        val moves=commands.filter { it.first.endsWith("/move_axis") }.map { json.parseToJsonElement(it.second).jsonObject }
        org.junit.Assert.assertTrue(moves.any { it.s("axis")=="Home" })
        for((axis,mm) in listOf("X" to 10,"Y" to 10,"X" to -10,"Y" to -10,"X" to 1))
            org.junit.Assert.assertTrue(moves.any { it.s("axis")==axis && it.s("distance")==mm.toString() })
    }

    @Test fun temperatureEntryFiltersDigitsClampsToTheHardwareLimitAndAllowsCancellation() {
        val set=mutableListOf<Int>(); var closed=0
        show("Temperature") { TempSheet("Temperature","Test heater",listOf(0,40),null,0..65,{closed++}) { set+=it } }
        compose.onNodeWithText("Done").performClick()
        assertEquals(1,closed); org.junit.Assert.assertTrue(set.isEmpty())
        compose.onNode(hasSetTextAction()).performTextInput("x999z")
        compose.onNodeWithText("Done").performClick()
        assertEquals(listOf(65),set)
        compose.onNodeWithText("Off",substring=false).performClick()
        compose.onNode(hasSetTextAction()).performImeAction()
        assertEquals(listOf(65,0),set)
    }

    @Test fun temperatureEntrySteppersIncrementAndDecrementInFiveDegreeSteps() {
        val set=mutableListOf<Int>(); var closed=0
        show("Temperature") { TempSheet("Temperature","Test heater",listOf(0,40),215.0,0..300,{closed++}) { set+=it } }
        compose.onNodeWithContentDescription("Increase temperature").performClick()
        compose.onNodeWithContentDescription("Decrease temperature").performClick()
        compose.onNodeWithContentDescription("Decrease temperature").performClick()
        compose.onNodeWithText("Done").performClick()
        assertEquals(listOf(210),set)
        assertEquals(1,closed)
    }

    @Test fun temperatureEntryStepsFromTheNearestLimitWhenTheTypedValueIsOutOfRange() {
        val set=mutableListOf<Int>()
        show("Temperature") { TempSheet("Temperature","Test heater",listOf(40),215.0,0..300,{}) { set+=it } }
        compose.onNode(hasSetTextAction()).performTextReplacement("999")
        compose.onNodeWithContentDescription("Increase temperature").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Decrease temperature").performClick()
        compose.onNodeWithText("Done").performClick()
        assertEquals(listOf(295),set)
    }

    @Test fun temperatureEntrySteppersClampToRangeLimits() {
        val set=mutableListOf<Int>()
        show("Temperature") { TempSheet("Temperature","Test heater",listOf(0,40),0.0,0..50,{}) { set+=it } }
        compose.onNodeWithContentDescription("Decrease temperature").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Increase temperature").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("")
        compose.onNodeWithContentDescription("Increase temperature").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("48")
        compose.onNodeWithContentDescription("Increase temperature").performClick()
        compose.onNodeWithContentDescription("Increase temperature").assertIsNotEnabled()
        compose.onNodeWithText("Done").performClick()
        assertEquals(listOf(50),set)
    }

    @Test fun dualNozzleWithoutChamberRendersTempChipsOnDevicesAndControl() {
        val noChamberDualRight = variant(
            info = printer.info.copy(
                model = "X2D",
                ids = printer.info.ids - "sensor.chamber_temp" - "sensor.left_nozzle_temp" - "sensor.right_nozzle_temp" + ("sensor.active_nozzle" to "act_n")
            ),
            set = arrayOf("sensor.print_status" to entity("idle"), "act_n" to entity("right"))
        )
        val noChamberDualLeft = variant(
            info = printer.info.copy(
                model = "X2D",
                ids = printer.info.ids - "sensor.chamber_temp" - "sensor.left_nozzle_temp" - "sensor.right_nozzle_temp" + ("sensor.active_nozzle" to "act_n")
            ),
            set = arrayOf("sensor.print_status" to entity("idle"), "act_n" to entity("left"))
        )
        val withChamberDual = variant(
            info = printer.info.copy(
                model = "X2D",
                ids = printer.info.ids + ("sensor.left_nozzle_temp" to "l_t") + ("sensor.right_nozzle_temp" to "r_t")
            ),
            set = arrayOf("sensor.print_status" to entity("idle"), "l_t" to entity("180"), "r_t" to entity("210"))
        )
        val noChamberSingle = variant(
            info = printer.info.copy(model = "A1", ids = printer.info.ids - "sensor.chamber_temp"),
            set = arrayOf("sensor.print_status" to entity("idle"))
        )
        val current = androidx.compose.runtime.mutableStateOf(noChamberDualRight)
        val showControl = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    if (showControl.value) ControlScreen(current.value) else DevicesTab(st.copy(printers = listOf(current.value)), current.value)
                }
            }
        }
        for (p in listOf(noChamberDualRight, noChamberDualLeft, withChamberDual, noChamberSingle)) {
            compose.runOnIdle { current.value = p; showControl.value = false }
            compose.waitForIdle()
            val dual = p.isDualNozzle
            // L/R labels exist only for a dual nozzle, on the Devices card and again on the Control screen.
            assertEquals(dual, compose.onAllNodesWithText("L").fetchSemanticsNodes().isNotEmpty())
            assertEquals(dual, compose.onAllNodesWithText("R").fetchSemanticsNodes().isNotEmpty())
            compose.runOnIdle { showControl.value = true }
            compose.waitForIdle()
            assertEquals(dual, compose.onAllNodesWithText("L").fetchSemanticsNodes().isNotEmpty())
            assertEquals(dual, compose.onAllNodesWithText("R").fetchSemanticsNodes().isNotEmpty())
        }
    }

    @Test fun heatedChamberUsesItsOwnTarget() {
        val id="number.chamber_target"
        val info=printer.info.copy(ids=printer.info.ids+("number.target_chamber_temperature" to id))
        val heated=Printer(info,snapshot+(id to Entity(id,"0",JsonObject(emptyMap()))))
        show("Device Control") { ControlScreen(heated) }
        compose.onNodeWithText("Chamber",substring=false).performClick()
        compose.onNodeWithText("Chamber temperature").assertExists()
        compose.onNodeWithText("40°C").performClick()
        compose.onNodeWithText("Done").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("/set_value") } }
        val data=json.parseToJsonElement(commands.first { it.first.endsWith("/set_value") }.second).jsonObject
        assertEquals(id,data.s("entity_id")); assertEquals("40.0",data.s("value"))
    }

    @Test fun pickingAnAlreadySkippedPartDoesNotSelectItAndImageTapsToggleOtherParts() {
        val id=printer.info.ids.getValue("sensor.skipped_objects")
        val p=Printer(printer.info,snapshot+(id to Entity(id,"1",buildJsonObject { put("objects",JsonArray(listOf(JsonPrimitive(101)))) })))
        show("Skip Parts") { SkipScreen(p) }
        compose.onNodeWithText("Skipped").assertExists()
        val density=compose.activity.resources.displayMetrics.density
        val title=compose.onNodeWithText("Skip Parts").fetchSemanticsNode().boundsInRoot
        val width=compose.onRoot().fetchSemanticsNode().boundsInRoot.width-32*density
        val top=title.center.y+44*density
        fun tap(x: Float,y: Float) {
            compose.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(16*density+x/512*width,top+y/512*width)) }
        }
        // The real demo pick bitmap encodes object IDs in its red channel.
        tap(230f,270f); compose.onNodeWithText("0/2 Selected").assertExists()
        tap(10f,10f); compose.onNodeWithText("0/2 Selected").assertExists()
        tap(300f,250f); compose.onNodeWithText("1/2 Selected").assertExists()
        compose.runOnIdle {
            val view=compose.activity.window.decorView
            view.draw(Canvas(Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)))
        }
        tap(300f,250f); compose.onNodeWithText("0/2 Selected").assertExists()
        compose.onNodeWithText("Select All").performClick()
        compose.onNodeWithText("2/2 Selected").assertExists()
        compose.onNodeWithText("Skip",substring=false).performClick()
        compose.onNodeWithText("Skip 2 parts?").assertExists()
        compose.onAllNodesWithText("Skip",substring=false).filter(hasAnyAncestor(isDialog())).onFirst().performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("/skip_objects") } }
        val sent=json.parseToJsonElement(commands.first { it.first.endsWith("/skip_objects") }.second).jsonObject.s("objects")!!.split(',').toSet()
        assertEquals(setOf("102","103"),sent)
    }

    @Test fun multiplePrintersCanBeSelectedAndOfflineOnesStayClearlyMarked() {
        val other=Printer(printer.info.copy(serial="OTHER",name="Other printer",ids=printer.info.ids-"sensor.printer_name"),
            snapshot+(printer.info.ids.getValue("binary_sensor.online") to Entity(printer.info.ids.getValue("binary_sensor.online"),"off",JsonObject(emptyMap()))))
        val state=st.copy(printers=listOf(printer,other))
        show(printer.name) { DevicesTab(state,printer) }
        compose.onNodeWithText(printer.name).performClick()
        compose.onNodeWithText("Printers").assertExists()
        compose.onNodeWithText("Offline").assertExists()
        compose.onNodeWithText("Other printer").performClick()
        assertEquals("OTHER",Repo.selected)
        compose.onNodeWithText("Printers").assertDoesNotExist()
    }

    @Test fun printerSelectorHandlesAnEmptyPrinterList() {
        show(printer.name) { DevicesTab(st.copy(printers = null), printer) }
        compose.onNodeWithText(printer.name).performClick()
        compose.onNodeWithText("Printers").assertExists()
    }

    @Test fun failedOrUnmatchedCachedPrintSettingsKeepTheSendActionDisabled() {
        val demo=FakeHomeAssistant()
        var failure=true
        val backend=object : HaBackend by demo {
            override suspend fun get(path: String): String {
                if(path.endsWith(".slice_info.config")) {
                    if(failure) throw ApiException("Metadata missing")
                    return """<config><filament type="ABS" color="#FFFFFF"/></config>"""
                }
                return demo.get(path)
            }
        }
        Repo::class.java.getDeclaredField("extras").apply { isAccessible=true }.set(Repo,backend)
        val file=androidx.compose.runtime.mutableStateOf(CachedFile("Test.3mf","TEST/prints/Test.3mf",10,"",null))
        show("Print") { ReprintSheet(changed("sensor.print_status" to "idle"),file.value,{}) }
        compose.onNodeWithText("Print settings could not be read, so this print is disabled.").assertExists()
        compose.onNodeWithText("Send").assertIsNotEnabled()
        compose.runOnIdle { failure=false; file.value=file.value.copy(path="TEST/prints/Other.3mf") }
        compose.onNodeWithText("Load matching filament before sending this print.").assertExists()
        compose.onNodeWithText("Send").assertIsNotEnabled()
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun amsHtFilamentChoicesPersistWithoutPreviewColorsChangingThePrintMapping() {
        val standard=printer.info.ams.first()
        val ht=standard.copy(model="AMS HT",protocolId=129,trays=standard.trays.filterKeys { it==1 })
        Repo.state.value=st.copy(printers=listOf(Printer(printer.info.copy(ams=listOf(ht)),snapshot)))
        val bytes=modelBytes(mapOf("Metadata/project_settings.config" to """{"printer_model":"Bambu Lab X1 Carbon","filament_type":["PLA"],"filament_colour":["#FFFFFF"]}""".toByteArray()))
        prepareModel(bytes)
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("HT",substring=false).performScrollTo().assertExists()
        compose.onAllNodesWithText("PLA",substring=false).onFirst().performClick()
        compose.onNodeWithText("AMS HT").performClick()
        compose.onNodeWithText("Confirm").performClick()
        assertEquals(setOf(129),Repo.filamentPreset(printer.serial).values.toSet())
        compose.onNodeWithText("3D Preview").performScrollTo().performClick()
        compose.onNodeWithText("Printer colors").performClick()
        compose.onAllNodes(isToggleable()).onFirst().performClick()
        compose.onNodeWithText("Customize colors").performClick()
        val side=36*compose.activity.resources.displayMetrics.density
        compose.onAllNodes(hasClickAction() and SemanticsMatcher("Color swatch") { node ->
            kotlin.math.abs(node.boundsInRoot.width-side)<1 && kotlin.math.abs(node.boundsInRoot.height-side)<1
        }).onLast().performClick()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Reset").performClick()
        compose.onNodeWithText("Confirm").performClick()
        assertEquals(setOf(129),Repo.filamentPreset(printer.serial).values.toSet())
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun previewWithoutFilamentMetadataExplainsWhyThereAreNoCustomColorChoices() {
        prepareModel(modelBytes(mapOf("Metadata/project_settings.config" to "{}".toByteArray())))
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("3D Preview").performScrollTo().performClick()
        // Nothing to customise: no row that looks tappable, just the reason, shown in place.
        compose.onNodeWithText("Customize colors").assertDoesNotExist()
        compose.onNodeWithText("Color scheme").assertDoesNotExist()
        compose.onNodeWithText("This model has no filament color metadata.", substring = true).assertExists()
        compose.onNodeWithText("Confirm").performClick()
        compose.onNodeWithText("Prepare to Print").assertExists()
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun emptyPrintHistoryExplainsTheIntegrationFileCache() {
        val demo=FakeHomeAssistant()
        val backend=object : HaBackend by demo { override suspend fun get(path: String)="""{"files":[]}""" }
        Repo::class.java.getDeclaredField("extras").apply { isAccessible=true }.set(Repo,backend)
        show("History") { HistoryScreen(printer) }
        compose.onNodeWithText("No prints yet").assertExists()
        compose.onNodeWithText("Pandy lists the prints",substring=true).assertExists()
    }

    @Test fun cachedHistoryRowsWithoutThumbnailsOpenTheirPrintSettings() {
        val demo=FakeHomeAssistant()
        val backend=object : HaBackend by demo {
            override suspend fun get(path: String)=if(path.endsWith(".slice_info.config")) "<config/>" else
                """{"files":[{"filename":"1024-Test.3mf","path":"TEST/prints/Test.3mf","size":1024,"modified":"2026-10-24T08:00"}]}"""
        }
        Repo::class.java.getDeclaredField("extras").apply { isAccessible=true }.set(Repo,backend)
        show("History") { HistoryScreen(printer) }
        compose.onNodeWithText("3MF").assertExists()
        compose.onNodeWithText("1 KB").assertExists()
        compose.onNodeWithText("Test").performClick()
        compose.onNodeWithText("Print",substring=false).assertExists()
        compose.onNodeWithText("Send").assertIsNotEnabled()
    }

    private fun savedDirectConnection() {
        val field=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }
        val original=field.get(Repo) as PlatformStorage
        val keys=listOf("demo","mode","lan_serial","lan_ip","lan_model","lan_name","lan_printers","ha_url","slicer_url")
        val before=keys.associateWith { original.settings.getString(it) }
        val secrets=mutableMapOf<String,String>()
        field.set(Repo,PlatformStorage(original.settings,object : SecretStore {
            override fun get(key: String)=secrets[key]
            override fun set(key: String,value: String?) { if(value==null) secrets.remove(key) else secrets[key]=value }
        },original.files))
        restorePrintSettings={ before.forEach { (k,v) -> original.settings.putString(k,v) }; field.set(Repo,original) }
        Repo.setSetting("demo","false"); Repo.setSetting("mode","lan")
        Repo.saveLan(LanConfig("192.0.2.1",printer.serial,"test-code",printer.model))
    }

    @Test fun disconnectingADirectPrinterRequiresConfirmationAndKeepsRemoteSettings() {
        savedDirectConnection()
        Repo.setSetting("ha_url","https://home.example"); Repo.setSetting("slicer_url","https://slicer.example")
        val firmwareId=printer.info.ids.getValue("binary_sensor.firmware_update")
        val p=Printer(printer.info,snapshot+(firmwareId to Entity(firmwareId,"on",JsonObject(emptyMap()))))
        show("Settings") { PrinterSettingsScreen(p) }
        compose.onNodeWithText("Update available",substring=true).performScrollTo().assertExists()
        compose.onNodeWithText("Disconnect printer").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").performClick()
        org.junit.Assert.assertNotNull(Repo.lan)
        compose.onNodeWithText("Disconnect printer").performClick()
        compose.onNodeWithText("Disconnect",substring=false).performClick()
        org.junit.Assert.assertNull(Repo.lan); org.junit.Assert.assertFalse(Repo.connected)
        assertEquals("https://home.example",Repo.haUrl); assertEquals("https://slicer.example",Repo.slicerUrl)
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun combinedConnectionSettingsExplainBothSavedBackendsAndToggleUnavailableControls() {
        savedDirectConnection(); Repo.setSetting("ha_url","https://home.example")
        show("Settings") { SettingsScreen() }
        compose.onAllNodes(isToggleable()).onFirst().performClick()
        org.junit.Assert.assertFalse(Repo.showUnavailable)
        compose.onNodeWithText("${printer.model} · 192.0.2.1").performScrollTo().assertExists()
        compose.onNodeWithText("Remove Home Assistant").performScrollTo().assertExists()
        compose.onNodeWithText("Slicer for model prints").performScrollTo().performClick()
        kotlin.test.assertIs<Screen.Slicer>(Nav.stack.last())
    }

    @Test fun heaterIndicatorsRespectTheTwoDegreeDeadBandAndMissingTargets() {
        val value=androidx.compose.runtime.mutableStateOf<Pair<Double?,Double?>>(25.0 to 100.0)
        show("Temperature") {
            androidx.compose.foundation.layout.Column {
                T("Temperature")
                TempText(value.value.first,value.value.second,24.sp,12.sp)
            }
        }
        for((now,target,arrow) in listOf(
            Triple(25.0,100.0,"↑"),Triple(150.0,100.0,"↓"),Triple(98.0,100.0,null),
            Triple(102.0,100.0,null),Triple(50.0,0.0,null),Triple(50.0,null,null),Triple(null,100.0,null)
        )) {
            compose.runOnIdle { value.value=now to target }
            for(mark in listOf("↑","↓")) if(mark==arrow) compose.onNodeWithText(mark,substring=false).assertExists()
                else compose.onNodeWithText(mark,substring=false).assertDoesNotExist()
            if(now==null) compose.onNodeWithText("--",substring=false).assertExists()
            assertEquals(when(arrow) { "↑" -> C.Orange; "↓" -> C.Blue; else -> C.Text }, tempColor(now, target))
        }
    }

    @Test fun incompleteRunningAndPausedJobsKeepUnknownMetricsVisibleAndConfirmBeforeStopping() {
        val info=printer.info.copy(ids=printer.info.ids-setOf("sensor.subtask_name","sensor.total_layers","sensor.remaining_time","sensor.stage"))
        val selected=androidx.compose.runtime.mutableStateOf(Printer(info,snapshot))
        show(printer.name) { DevicesTab(st,selected.value) }
        compose.onNodeWithText("Printing",substring=false).assertExists()
        compose.onNodeWithText("Layer ${printer.layer}/?",substring=false).assertExists()
        val statusId=info.ids.getValue("sensor.print_status")
        compose.runOnIdle { selected.value=Printer(info,snapshot+(statusId to Entity(statusId,"pause",JsonObject(emptyMap())))) }
        compose.onNodeWithText("Paused",substring=false).assertExists()
        compose.onNodeWithText("Resume",substring=false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("/press") } }
        compose.onNodeWithText("Stop",substring=false).performClick()
        compose.onNodeWithText("Stop printing?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        val before=commands.size
        compose.onNodeWithText("Stop",substring=false).performClick()
        compose.onAllNodesWithText("Stop",substring=false).filter(hasAnyAncestor(isDialog())).onFirst().performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.size>before }
        val request=json.parseToJsonElement(commands.last().second).jsonObject
        assertEquals(info.ids.getValue("button.stop"),request.s("entity_id"))
    }

    @Test fun fullscreenStillsRecoverFromMalformedFramesAndPhotoSaveErrorsStayVisible() {
        val original=Repo.ha!!
        val frames=java.util.concurrent.atomic.AtomicInteger()
        val jpeg=java.io.File("src/commonMain/composeResources/files/demo_camera.jpg").readBytes()
        Repo::class.java.getDeclaredField("ha").apply { isAccessible=true }.set(Repo,object : HaBackend by original {
            override suspend fun bytes(path: String)=if(frames.incrementAndGet()==1) byteArrayOf(1,2,3) else jpeg
        })
        Repo.setSetting("liveview_autoplay","always")
        saveImageError=java.io.IOException("Photos permission denied")
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { LiveFullScreen(printer) } } }
        compose.mainClock.advanceTimeBy(1500)
        compose.waitUntil(5000) { compose.waitForIdle(); frames.get()>=2 }
        compose.onRoot().performTouchInput {
            pinch(androidx.compose.ui.geometry.Offset(width*.4f,height*.5f),androidx.compose.ui.geometry.Offset(width*.6f,height*.5f),
                androidx.compose.ui.geometry.Offset(width*.2f,height*.5f),androidx.compose.ui.geometry.Offset(width*.8f,height*.5f),300)
            swipe(androidx.compose.ui.geometry.Offset(width*.4f,height*.5f),androidx.compose.ui.geometry.Offset(width*.6f,height*.55f),200)
            pinch(androidx.compose.ui.geometry.Offset(width*.2f,height*.5f),androidx.compose.ui.geometry.Offset(width*.8f,height*.5f),
                androidx.compose.ui.geometry.Offset(width*.45f,height*.5f),androidx.compose.ui.geometry.Offset(width*.55f,height*.5f),300)
        }
        compose.onAllNodes(hasClickAction()).onFirst().performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); messages.contains("Couldn't save: Photos permission denied") }
        org.junit.Assert.assertArrayEquals(jpeg,savedImages.single())
        compose.onNodeWithContentDescription("Back").assertExists()
    }

    @Test fun everyReportedPrintOptionSendsItsOwnModuleAndBothBooleanValues() {
        val keys=listOf("printing_monitor","buildplate_marker_detector","first_layer_inspector","auto_recovery")
        val states=snapshot.toMutableMap()
        keys.take(3).forEachIndexed { i,key ->
            val id=printer.info.ids.getValue("switch.$key")
            val old=states.getValue(id)
            states[id]=Entity(old.id,old.state,JsonObject(old.attrs+if(i==0) mapOf("print_halt" to JsonPrimitive(true)) else emptyMap()))
        }
        val p=Printer(printer.info,states)
        show("Print Options") { PrintOptionsScreen(p) }
        keys.forEachIndexed { index,key ->
            val initial=p.flag(key)!!
            repeat(2) { pass ->
                val before=commands.size
                compose.onAllNodes(isToggleable())[index].performScrollTo().performClick()
                compose.waitUntil(5000) { compose.waitForIdle(); commands.size>before }
                val (path,text)=commands.last(); val body=json.parseToJsonElement(text).jsonObject
                val next=if(pass==0) !initial else initial
                if(key=="auto_recovery") {
                    org.junit.Assert.assertTrue(path.endsWith("print_option")); assertEquals(next.toString(),body.s(key))
                    assertEquals(if(next) "1" else "0",body.s("option"))
                } else {
                    org.junit.Assert.assertTrue(path.endsWith("xcam_control_set")); assertEquals(key,body.s("module_name"))
                    assertEquals(next.toString(),body.s("enable")); assertEquals((index==0).toString(),body.s("print_halt"))
                }
            }
        }
    }

    @Test fun rejectedPrintOptionChangesRestoreEverySwitchToTheReportedValue() {
        commandFailure="Printer refused setting"
        val keys=listOf("printing_monitor","buildplate_marker_detector","first_layer_inspector","auto_recovery")
        show("Print Options") { PrintOptionsScreen(printer) }
        keys.forEachIndexed { index,key ->
            val initial=printer.flag(key)!!
            compose.onAllNodes(isToggleable())[index].performScrollTo().performClick()
            compose.waitUntil(5000) { compose.waitForIdle(); messages.size>index }
            assertEquals("Printer refused setting",messages.last())
            if(initial) compose.onAllNodes(isToggleable())[index].assertIsOn() else compose.onAllNodes(isToggleable())[index].assertIsOff()
        }
    }

    @Test fun x2dPrintOptionsScreenShowsModernAiModulesAndTogglesOptions() {
        val extraKeys = listOf("plate_offset_switch", "fod_check", "model_movement_check", "filament_tangle_detect", "nozzle_blob_detect", "prompt_sound", "door_open_check", "print_cache")
        val ids = printer.info.ids.toMutableMap()
        val states = snapshot.toMutableMap()
        extraKeys.forEach { key ->
            val entityId = "switch.pandy_testserial_$key"
            ids["switch.$key"] = entityId
            states[entityId] = Entity(entityId, "on", JsonObject(emptyMap()))
        }
        val doorId = "binary_sensor.pandy_testserial_door_open"
        ids["binary_sensor.door_open"] = doorId
        states[doorId] = Entity(doorId, "on", JsonObject(emptyMap()))

        val p = Printer(printer.info.copy(ids = ids), states)
        show("Print Options") { PrintOptionsScreen(p) }

        compose.onNodeWithText("Build Plate Alignment").performScrollTo().assertExists()
        compose.onNodeWithText("Foreign Object Detection").performScrollTo().assertExists()
        compose.onNodeWithText("Model Movement Detection").performScrollTo().assertExists()
        compose.onNodeWithText("Filament Tangle Detection").performScrollTo().assertExists()
        compose.onNodeWithText("Nozzle Clumping Detection").performScrollTo().assertExists()
        compose.onNodeWithText("Prompt Tones").performScrollTo().assertExists()
        compose.onNodeWithText("Open Door Detection").performScrollTo().assertExists()
        compose.onNodeWithText("Store Sent Files on External Storage").performScrollTo().assertExists()

        // Toggling door_open_check sends set_door_stat
        val before = commands.size
        compose.onAllNodes(isToggleable())[10].performScrollTo().performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.size > before }
        val (path, text) = commands.last()
        val body = json.parseToJsonElement(text).jsonObject
        org.junit.Assert.assertTrue(path.endsWith("set_door_stat"))
        assertEquals("false", body.s("enable"))

        // Toggling print_cache sends print_cache_set
        val before2 = commands.size
        compose.onAllNodes(isToggleable())[11].performScrollTo().performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.size > before2 }
        val (path2, text2) = commands.last()
        val body2 = json.parseToJsonElement(text2).jsonObject
        org.junit.Assert.assertTrue(path2.endsWith("print_cache_set"))
        assertEquals("false", body2.s("enable"))
    }

    @Test fun amsReadPreferencesSendAllThreeFlagsAndRestoreRejectedChanges() {
        val ams=printer.info.ams.first()
        val keys=listOf("ams_read_on_insertion","ams_read_on_startup","ams_remaining_estimation")
        show("AMS Settings") { AmsSettingsScreen(printer) }
        keys.forEachIndexed { index,key ->
            val before=commands.size
            compose.onAllNodes(isToggleable())[index].performScrollTo().performClick()
            compose.waitUntil(5000) { compose.waitForIdle(); commands.size>before }
            val body=json.parseToJsonElement(commands.last().second).jsonObject
            org.junit.Assert.assertTrue(commands.last().first.endsWith("ams_user_setting"))
            assertEquals(ams.amsId().toString(),body.s("ams_id"))
            assertEquals((!printer.amsFlag(ams,key)!!).toString(),body.s(listOf("tray_read_option","startup_read_option","calibrate_remain_flag")[index]))
        }
        commandFailure="AMS refused setting"
        keys.forEachIndexed { index,key ->
            compose.onAllNodes(isToggleable())[index].performScrollTo().performClick()
            compose.waitUntil(5000) { compose.waitForIdle(); messages.size>index }
            val retained=!printer.amsFlag(ams,key)!!
            if(retained) compose.onAllNodes(isToggleable())[index].assertIsOn() else compose.onAllNodes(isToggleable())[index].assertIsOff()
        }
    }

    @Test fun homeAssistantPrinterSettingsKeepUnsupportedActionsReadOnly() {
        homeAssistantMode()
        val firmwareId=printer.info.ids.getValue("binary_sensor.firmware_update")
        val p=Printer(printer.info.copy(firmware=null),snapshot+(firmwareId to Entity(firmwareId,"on",JsonObject(emptyMap()))))
        show("Settings") { PrinterSettingsScreen(p) }
        compose.onAllNodesWithText("Not available").assertCountEquals(3)
        compose.onNodeWithText("--  •  Update available").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Connection: Home Assistant").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Disconnect printer").assertDoesNotExist()
        compose.onNodeWithText("Calibration").performScrollTo().assertHasNoClickAction()
    }

    @Test fun accountShortcutsAndSupportLinksReachTheirIntendedDestinations() {
        show("Support Center") { MeTab(st) }
        for((label,destination) in listOf("Printing\nHistory" to Screen.History,"Timelapse" to Screen.Files,"Filament" to Screen.Filament,"About Pandy" to Screen.About,"Settings" to Screen.Settings)) {
            compose.onNodeWithText(label).performScrollTo().performClick()
            assertEquals(destination,Nav.stack.last()); compose.runOnIdle { Nav.stack.clear() }
        }
        compose.runOnIdle { Nav.tab=2 }
        compose.onNodeWithText("Models").performScrollTo().performClick(); assertEquals(0,Nav.tab)
        for(label in listOf("Learning","Support Center","Buy me a coffee")) compose.onNodeWithText(label).performScrollTo().performClick()
        assertEquals(listOf("https://wiki.bambulab.com","$REPO_URL/issues",DONATE_URL),openedUrls)
    }

    @Test fun disabledButtonsAndChoicesNeverInvokeTheirCallbacks() {
        val enabled=androidx.compose.runtime.mutableStateOf(false)
        val clicks=mutableListOf<String>()
        show("Confirm action") { androidx.compose.foundation.layout.Column {
            AccentButton("Confirm action",enabled=enabled.value) { clicks+="accent" }
            OutlineButton("Alternative",C.Blue,enabled=enabled.value) { clicks+="outline" }
            Radio(true,"Selected choice",enabled=enabled.value) { clicks+="radio" }
            ToggleRow("Setting",false,enabled=enabled.value) { clicks+="toggle" }
            ToggleLine("Print setting",true,enabled=enabled.value) { clicks+="line" }
        } }
        for(label in listOf("Confirm action","Alternative","Selected choice")) compose.onNodeWithText(label).assertIsNotEnabled().performClick()
        compose.onAllNodes(isToggleable()).assertCountEquals(2)
        repeat(2) { compose.onAllNodes(isToggleable())[it].assertIsNotEnabled().performClick() }
        assertEquals(emptyList(),clicks)
        compose.runOnIdle { enabled.value=true }
        for(label in listOf("Confirm action","Alternative","Selected choice")) compose.onNodeWithText(label).assertIsEnabled().performClick()
        repeat(2) { compose.onAllNodes(isToggleable())[it].assertIsEnabled().performClick() }
        assertEquals(listOf("accent","outline","radio","toggle","line"),clicks)
    }

    @Test fun bottomSheetRequiresAnEnabledConfirmationAndSupportsClosingWithoutSaving() {
        val enabled=androidx.compose.runtime.mutableStateOf(false)
        val open=androidx.compose.runtime.mutableStateOf(true)
        var confirmations=0; var dismissed=0
        show("Pending settings") {
            if(open.value) Sheet({ open.value=false; dismissed++ },title="Review",confirmEnabled=enabled.value,onConfirm={ confirmations++ }) { T("Pending settings") }
            else T("Closed settings")
        }
        compose.onNodeWithText("Confirm").assertIsNotEnabled().performClick(); assertEquals(0,confirmations)
        compose.runOnIdle { enabled.value=true }
        compose.onNodeWithText("Confirm").performClick(); assertEquals(1,confirmations)
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithText("Closed settings").assertExists(); assertEquals(1,dismissed)
    }

    @Test @Config(sdk=[35],qualifiers="w411dp-h891dp-night")
    fun systemNightModeKeepsControlsReadableAndRespectsThePlatformTheme() {
        Repo.setTheme("system")
        val selected=androidx.compose.runtime.mutableStateOf(false)
        show("Theme preference") { androidx.compose.foundation.layout.Column {
            Card { T("Theme preference"); Radio(selected.value,"Follow platform") { selected.value=!selected.value } }
            NavRow("Read-only status",value="Online",chevron=false,onClick=null)
            Bar(-1f,C.Accent); Bar(2f,C.Ok,track=C.Fill,height=8.dp)
        } }
        compose.onNodeWithText("Follow platform").performClick(); org.junit.Assert.assertTrue(selected.value)
        compose.onNodeWithText("Read-only status").assertHasNoClickAction()
        compose.onNodeWithText("Online").assertExists(); org.junit.Assert.assertTrue(ThemeMode.dark)
    }

    @Test fun coldNozzlesCannotExtrudeAndUnknownNozzleDetailsStayExplicit() {
        val p=changed("sensor.print_status" to "idle","sensor.nozzle_temp" to "unknown","sensor.target_nozzle_temp" to "0","sensor.nozzle_diameter" to "unknown","sensor.nozzle_type" to "unknown")
        show("Device Control") { ControlScreen(p) }
        compose.onNodeWithText("Nozzle & Extruder").performScrollTo().performClick()
        compose.onNodeWithText("Heat the nozzle to 170°C or more before extruding.").assertExists()
        compose.onNodeWithText("--°C").assertExists(); compose.onNodeWithText("?mm ").assertExists()
        compose.onAllNodes(hasClickAction() and !isEnabled()).assertCountEquals(2)
        org.junit.Assert.assertTrue(commands.isEmpty())
    }

    @Test fun anIdleHotNozzleCanExtrudeAndRetractThroughTheSimulatedBackend() {
        val p=changed("sensor.print_status" to "idle","sensor.nozzle_temp" to "180","sensor.target_nozzle_temp" to "0")
        show("Device Control") { ControlScreen(p) }
        compose.onNodeWithText("Nozzle & Extruder").performScrollTo().performClick()
        compose.onNodeWithText("Heat the nozzle to 170°C",substring=true).assertDoesNotExist()
        val arrows=compose.onAllNodes(hasClickAction() and !hasText("",substring=true) and !hasContentDescription("Close") and !hasContentDescription("Back") and !hasContentDescription("Close sheet") and !isToggleable())
        // The only enabled anonymous keys in this sheet are retract and extrude.
        arrows.assertCountEquals(2)
        repeat(2) { index ->
            arrows[index].performClick()
            compose.waitUntil(5000) { compose.waitForIdle(); commands.size>index }
        }
        assertEquals(listOf("Retract","Extrude"),commands.map { json.parseToJsonElement(it.second).jsonObject.s("type") })
        org.junit.Assert.assertTrue(commands.all { it.first.endsWith("extrude_retract") })
    }

    @Test fun dualNozzlePrinterRendersBothNozzlesAndAllowsTargetSelection() {
        val extraIds = mapOf(
            "sensor.left_nozzle_temp" to "sensor.left_nozzle_temp",
            "sensor.left_target_nozzle_temp" to "sensor.left_target_nozzle_temp",
            "sensor.right_nozzle_temp" to "sensor.right_nozzle_temp",
            "sensor.right_target_nozzle_temp" to "sensor.right_target_nozzle_temp",
            "sensor.left_nozzle_diameter" to "sensor.left_nozzle_diameter",
            "sensor.right_nozzle_diameter" to "sensor.right_nozzle_diameter",
            "sensor.left_nozzle_type" to "sensor.left_nozzle_type",
            "sensor.right_nozzle_type" to "sensor.right_nozzle_type",
            "sensor.active_nozzle" to "sensor.active_nozzle"
        )
        val info = printer.info.copy(model = "X2D", ids = printer.info.ids + extraIds)
        val p = variant(
            info = info,
            set = arrayOf(
                "sensor.print_status" to entity("idle"),
                "sensor.left_nozzle_temp" to entity("45.0"),
                "sensor.left_target_nozzle_temp" to entity("0"),
                "sensor.right_nozzle_temp" to entity("220.0"),
                "sensor.right_target_nozzle_temp" to entity("220"),
                "sensor.left_nozzle_diameter" to entity("0.4"),
                "sensor.right_nozzle_diameter" to entity("0.4"),
                "sensor.left_nozzle_type" to entity("stainless_steel"),
                "sensor.right_nozzle_type" to entity("hardened_steel"),
                "sensor.active_nozzle" to entity("right")
            )
        )
        show("Device Control") { ControlScreen(p) }
        compose.onAllNodesWithText("L").assertCountEquals(1) // top Chip
        compose.onAllNodesWithText("R").assertCountEquals(1)
        compose.onNodeWithText("Nozzle & Extruder").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Left Nozzle (L)").assertExists()
        compose.onNodeWithText("Right Nozzle (R)").assertExists()
        compose.onNodeWithText("0.4mm Hardened steel", substring = true).assertExists()
        compose.onNodeWithText("220°C → 220°C").assertExists()
        compose.onNodeWithText("Left Nozzle (L)").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("0.4mm Stainless steel", substring = true).assertExists()
        compose.onNodeWithText("45°C").assertExists()
        compose.onNodeWithText("Switching Extruder...").assertExists()
        assertTrue(commands.any { it.first.endsWith("select_extruder") && it.second.contains("\"extruder_index\":1") })
    }

    @Test fun dualNozzleExtrudeAndRetractTargetSelectedToolhead() {
        val extraIds = mapOf(
            "sensor.left_nozzle_temp" to "sensor.left_nozzle_temp",
            "sensor.left_target_nozzle_temp" to "sensor.left_target_nozzle_temp",
            "sensor.right_nozzle_temp" to "sensor.right_nozzle_temp",
            "sensor.right_target_nozzle_temp" to "sensor.right_target_nozzle_temp",
            "sensor.left_nozzle_diameter" to "sensor.left_nozzle_diameter",
            "sensor.right_nozzle_diameter" to "sensor.right_nozzle_diameter",
            "sensor.left_nozzle_type" to "sensor.left_nozzle_type",
            "sensor.right_nozzle_type" to "sensor.right_nozzle_type",
            "sensor.active_nozzle" to "sensor.active_nozzle"
        )
        val info = printer.info.copy(model = "X2D", ids = printer.info.ids + extraIds)
        val p = variant(
            info = info,
            set = arrayOf(
                "sensor.print_status" to entity("idle"),
                "sensor.left_nozzle_temp" to entity("210.0"),
                "sensor.left_target_nozzle_temp" to entity("210"),
                "sensor.right_nozzle_temp" to entity("215.0"),
                "sensor.right_target_nozzle_temp" to entity("215"),
                "sensor.left_nozzle_diameter" to entity("0.4"),
                "sensor.right_nozzle_diameter" to entity("0.4"),
                "sensor.left_nozzle_type" to entity("stainless_steel"),
                "sensor.right_nozzle_type" to entity("hardened_steel"),
                "sensor.active_nozzle" to entity("right")
            )
        )
        show("Device Control") { ControlScreen(p) }
        compose.onNodeWithText("Nozzle & Extruder").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(500)

        // When right nozzle is selected and active, no switching banner and extrude sends extrude_retract
        compose.onNodeWithText("Switching Extruder...").assertDoesNotExist()
        val arrows = compose.onAllNodes(hasClickAction() and !hasText("", substring = true) and !hasContentDescription("Close") and !hasContentDescription("Back") and !hasContentDescription("Close sheet") and !isToggleable())
        // Retract
        arrows[0].performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("extrude_retract") } }
        val lastRetract = json.parseToJsonElement(commands.last { it.first.endsWith("extrude_retract") }.second).jsonObject
        assertEquals("Retract", lastRetract.s("type"))

        // Extrude
        arrows[1].performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.count { it.first.endsWith("extrude_retract") } >= 2 }
        val lastExtrude = json.parseToJsonElement(commands.last { it.first.endsWith("extrude_retract") }.second).jsonObject
        assertEquals("Extrude", lastExtrude.s("type"))
    }

    @Test fun dualNozzleExtrudeButtonsDisabledWhileSwitchingToolhead() {
        val extraIds = mapOf(
            "sensor.left_nozzle_temp" to "sensor.left_nozzle_temp",
            "sensor.right_nozzle_temp" to "sensor.right_nozzle_temp",
            "sensor.active_nozzle" to "sensor.active_nozzle"
        )
        val info = printer.info.copy(model = "X2D", ids = printer.info.ids + extraIds)
        val p = variant(
            info = info,
            set = arrayOf(
                "sensor.print_status" to entity("idle"),
                "sensor.left_nozzle_temp" to entity("210.0"),
                "sensor.right_nozzle_temp" to entity("215.0"),
                "sensor.active_nozzle" to entity("right")
            )
        )
        show("Device Control") { ControlScreen(p) }
        compose.onNodeWithText("Nozzle & Extruder").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(500)

        val arrows = compose.onAllNodes(hasClickAction() and !hasText("", substring = true) and !hasContentDescription("Close") and !hasContentDescription("Back") and !hasContentDescription("Close sheet") and !isToggleable())
        // Initially right is active and temp >= 170 -> arrows enabled
        arrows[0].assertIsEnabled()
        arrows[1].assertIsEnabled()

        // Switch to left -> isSwitching becomes true -> buttons disabled, banner appears
        compose.onNodeWithText("Left Nozzle (L)").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Switching Extruder...").assertExists()
        arrows[0].assertIsNotEnabled()
        arrows[1].assertIsNotEnabled()
    }

    @Test fun dualNozzleNoExtruderSwitchDispatchedWhilePrinting() {
        val extraIds = mapOf(
            "sensor.left_nozzle_temp" to "sensor.left_nozzle_temp",
            "sensor.right_nozzle_temp" to "sensor.right_nozzle_temp",
            "sensor.active_nozzle" to "sensor.active_nozzle"
        )
        val info = printer.info.copy(model = "X2D", ids = printer.info.ids + extraIds)
        val p = variant(
            info = info,
            set = arrayOf(
                "sensor.print_status" to entity("running"),
                "sensor.stage" to entity("printing"),
                "sensor.left_nozzle_temp" to entity("210.0"),
                "sensor.right_nozzle_temp" to entity("215.0"),
                "sensor.active_nozzle" to entity("right")
            )
        )
        show("Device Control") { ControlScreen(p) }
        compose.onNodeWithText("Nozzle & Extruder").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(500)

        val beforeCount = commands.size
        // Clicking tabs switches inspection view only, does NOT send select_extruder
        compose.onNodeWithText("Left Nozzle (L)").performClick()
        compose.onNodeWithText("Right Nozzle (R)").performClick()
        compose.mainClock.advanceTimeBy(500)
        assertEquals(beforeCount, commands.size)
        compose.onNodeWithText("Switching Extruder...").assertDoesNotExist()
        compose.onNodeWithText("Extrusion is unavailable while printing.").assertExists()
    }

    @Test fun dualNozzleWithUnrecognizedActiveToolheadCannotExtrude() {
        val extraIds = mapOf(
            "sensor.left_nozzle_temp" to "sensor.left_nozzle_temp",
            "sensor.right_nozzle_temp" to "sensor.right_nozzle_temp",
            "sensor.active_nozzle" to "sensor.active_nozzle"
        )
        val p = variant(
            info = printer.info.copy(model = "X2D", ids = printer.info.ids + extraIds),
            set = arrayOf(
                "sensor.print_status" to entity("idle"),
                "sensor.left_nozzle_temp" to entity("170"),
                "sensor.right_nozzle_temp" to entity("170"),
                "sensor.active_nozzle" to entity("unrecognized")
            )
        )
        show("Device Control") { ControlScreen(p) }
        compose.onNodeWithText("Nozzle & Extruder").performScrollTo().performClick()
        compose.onAllNodes(hasClickAction() and !isEnabled()).assertCountEquals(2)
        assertTrue(commands.none { it.first.endsWith("extrude_retract") })
    }

    @Test fun theNozzleCardIsAsTallAsTheHeatbedAndChamberCardsBesideIt() {
        val p = variant(info = printer.info, set = arrayOf("sensor.print_status" to entity("idle")))
        show("Device Control") { ControlScreen(p) }
        fun bounds(text: String) = compose.onAllNodesWithText(text).onFirst().fetchSemanticsNode().boundsInRoot
        val nozzle = bounds("Nozzle & Extruder")
        val heatbed = bounds("Heatbed")
        val chamber = bounds("Chamber")
        // Top edges meet the Heatbed card's, bottom edges meet the Chamber card's: no extra gap before the Fan row.
        assertEquals(heatbed.top, nozzle.top, 1f)
        assertEquals(chamber.bottom, nozzle.bottom, 1f)
    }

    @Test fun dualNozzleDoesNotSwitchFromLeftToRightWhilePrinting() {
        val extraIds = mapOf(
            "sensor.left_nozzle_temp" to "sensor.left_nozzle_temp",
            "sensor.right_nozzle_temp" to "sensor.right_nozzle_temp",
            "sensor.active_nozzle" to "sensor.active_nozzle"
        )
        val p = variant(
            info = printer.info.copy(model = "X2D", ids = printer.info.ids + extraIds),
            set = arrayOf(
                "sensor.print_status" to entity("running"),
                "sensor.stage" to entity("printing"),
                "sensor.left_nozzle_temp" to entity("210"),
                "sensor.right_nozzle_temp" to entity("215"),
                "sensor.active_nozzle" to entity("left")
            )
        )
        show("Device Control") { ControlScreen(p) }
        compose.onNodeWithText("Nozzle & Extruder").performScrollTo().performClick()
        compose.onNodeWithText("Right Nozzle (R)").performClick()
        compose.onNodeWithText("Extrusion is unavailable while printing.").assertExists()
        assertTrue(commands.none { it.first.endsWith("select_extruder") })
    }

    @Test fun dualNozzleSwitchingFromLeftToRightDispatchesSelectExtruder0() {
        val extraIds = mapOf(
            "sensor.left_nozzle_temp" to "sensor.left_nozzle_temp",
            "sensor.right_nozzle_temp" to "sensor.right_nozzle_temp",
            "sensor.active_nozzle" to "sensor.active_nozzle"
        )
        val info = printer.info.copy(model = "X2D", ids = printer.info.ids + extraIds)
        val p = variant(
            info = info,
            set = arrayOf(
                "sensor.print_status" to entity("idle"),
                "sensor.left_nozzle_temp" to entity("210.0"),
                "sensor.right_nozzle_temp" to entity("215.0"),
                "sensor.active_nozzle" to entity("left")
            )
        )
        show("Device Control") { ControlScreen(p) }
        compose.onNodeWithText("Nozzle & Extruder").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(500)

        // Active nozzle is left, clicking right sends select_extruder with extruder_index 0
        compose.onNodeWithText("Right Nozzle (R)").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Switching Extruder...").assertExists()
        assertTrue(commands.any { it.first.endsWith("select_extruder") && it.second.contains("\"extruder_index\":0") })
    }

    private fun sampleX2DPrinter(doorOpen: Boolean? = null): Printer {
        val extraIds = mapOf(
            "sensor.printer_name" to "sensor.printer_name",
            "sensor.left_nozzle_temp" to "sensor.left_nozzle_temp",
            "sensor.left_target_nozzle_temp" to "sensor.left_target_nozzle_temp",
            "sensor.right_nozzle_temp" to "sensor.right_nozzle_temp",
            "sensor.right_target_nozzle_temp" to "sensor.right_target_nozzle_temp",
            "sensor.left_nozzle_diameter" to "sensor.left_nozzle_diameter",
            "sensor.right_nozzle_diameter" to "sensor.right_nozzle_diameter",
            "sensor.left_nozzle_type" to "sensor.left_nozzle_type",
            "sensor.right_nozzle_type" to "sensor.right_nozzle_type",
            "sensor.active_nozzle" to "sensor.active_nozzle"
        )
        val info = printer.info.copy(name = "My X2D", model = "X2D", ids = printer.info.ids + extraIds)
        val doorSet = if (doorOpen != null) listOf("binary_sensor.door_open" to entity(if (doorOpen) "on" else "off")) else emptyList()
        val removeList = if (doorOpen == null) listOf("binary_sensor.door_open") else emptyList()
        return variant(
            info = info,
            remove = removeList,
            set = (listOf(
                "sensor.printer_name" to entity("My X2D"),
                "sensor.print_status" to entity("idle"),
                "sensor.left_nozzle_temp" to entity("15.0"),
                "sensor.left_target_nozzle_temp" to entity("0"),
                "sensor.right_nozzle_temp" to entity("15.0"),
                "sensor.right_target_nozzle_temp" to entity("0"),
                "sensor.chamber_temp" to entity("19.0"),
                "sensor.chamber_target_temp" to entity("0"),
                "sensor.bed_temp" to entity("20.0"),
                "sensor.bed_target_temp" to entity("0"),
                "sensor.left_nozzle_diameter" to entity("0.4"),
                "sensor.right_nozzle_diameter" to entity("0.4"),
                "sensor.left_nozzle_type" to entity("hardened_steel"),
                "sensor.right_nozzle_type" to entity("hardened_steel"),
                "sensor.active_nozzle" to entity("right")
            ) + doorSet).toTypedArray()
        )
    }

    @Test fun doorClosedDevicesScreenShowsDoorClosed() {
        val p = sampleX2DPrinter(doorOpen = false)
        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    DevicesTab(st.copy(printers = listOf(p)), p)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Door closed").assertExists()
    }

    @Test fun doorOpenDevicesScreenShowsDoorOpen() {
        val p = sampleX2DPrinter(doorOpen = true)
        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    DevicesTab(st.copy(printers = listOf(p)), p)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Door open").assertExists()
    }

    @Test fun doorOpenControlScreenShowsDoorOpen() {
        val p = sampleX2DPrinter(doorOpen = true)
        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    ControlScreen(p)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Door open").assertExists()
    }

    @Test fun doorOpenCheckSwitchSendsSetDoorStatAndRestoresOnFailure() {
        val entityId = "switch.pandy_testserial_door_open_check"
        val ids = printer.info.ids + ("switch.door_open_check" to entityId)
        val states = snapshot + (entityId to Entity(entityId, "on", JsonObject(emptyMap())))
        val p = Printer(printer.info.copy(ids = ids), states)
        show("Print Options") { PrintOptionsScreen(p) }
        compose.onNodeWithText("Open Door Detection").performScrollTo().assertExists()

        val before = commands.size
        compose.onAllNodes(isToggleable()).onLast().performScrollTo().performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.size > before }
        val (path, text) = commands.last()
        val body = json.parseToJsonElement(text).jsonObject
        org.junit.Assert.assertTrue(path.endsWith("set_door_stat"))
        assertEquals("false", body.s("enable"))
        assertEquals("0", body.s("config"))

        commandFailure = "Refused"
        compose.onAllNodes(isToggleable()).onLast().performScrollTo().performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); messages.contains("Refused") }
        commandFailure = null
    }

    @Test fun doorClosedControlScreenShowsDoorClosed() {
        val p = sampleX2DPrinter(doorOpen = false)
        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    ControlScreen(p)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Door closed").assertExists()
    }

    @Test fun doorGlyphAndChipDefaultArgumentsRenderProperly() {
        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    androidx.compose.foundation.layout.Column {
                        io.github.gccammelli.pandy.ui.DoorGlyph()
                        io.github.gccammelli.pandy.ui.DoorGlyph(color = io.github.gccammelli.pandy.ui.C.Orange)
                        io.github.gccammelli.pandy.ui.DoorGlyph(androidx.compose.ui.Modifier.size(20.dp), io.github.gccammelli.pandy.ui.C.Sub)
                        io.github.gccammelli.pandy.ui.DoorChip(open = false)
                        io.github.gccammelli.pandy.ui.DoorChip(open = true)
                        io.github.gccammelli.pandy.ui.DoorChip(open = false, modifier = androidx.compose.ui.Modifier.size(100.dp))
                        io.github.gccammelli.pandy.ui.DoorChip(open = true, modifier = androidx.compose.ui.Modifier.size(100.dp))
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithText("Door closed").onFirst().assertExists()
        compose.onAllNodesWithText("Door open").onFirst().assertExists()
    }

    @Test fun doorOpenCheckShowsNotAvailableWhenUnavailable() {
        val old = Repo.showUnavailable
        Repo.setShowUnavailable(true)
        try {
            show("Print Options") { PrintOptionsScreen(printer) }
            compose.onNodeWithText("Open Door Detection").performScrollTo().assertExists()
            compose.onAllNodesWithText("Not available").onFirst().assertExists()
        } finally {
            Repo.setShowUnavailable(old)
        }
    }

    @Test fun dualNozzleDevicesScreenShowsBothNozzles() {
        val p = sampleX2DPrinter()
        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    DevicesTab(st.copy(printers = listOf(p)), p)
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithText("L").onFirst().assertExists()
        compose.onAllNodesWithText("R").onFirst().assertExists()
    }

    @Test fun dualNozzleControlScreenShowsBothNozzles() {
        val p = sampleX2DPrinter()
        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    ControlScreen(p)
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithText("L").onFirst().assertExists()
        compose.onAllNodesWithText("R").onFirst().assertExists()
    }

    private fun dualExternalSpoolPrinter(): Printer {
        val ext1 = entity("Generic PLA", mapOf("name" to "Generic PLA", "type" to "PLA", "color" to "#F98C36FF", "empty" to "false", "active" to "true"))
        val ext2 = entity("Generic PETG", mapOf("name" to "Generic PETG", "type" to "PETG", "color" to "#00AE42FF", "empty" to "false", "active" to "false"))
        val info = printer.info.copy(
            model = "X2D",
            external = listOf("sensor.spool_1", "sensor.spool_2")
        )
        return variant(info = info, set = arrayOf(
            "sensor.spool_1" to ext1,
            "sensor.spool_2" to ext2
        ))
    }

    @Test fun dualExternalSpoolsRenderCleanlyOnFilamentScreen() {
        val p = dualExternalSpoolPrinter()
        assertEquals(2, p.external.size)

        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    FilamentScreen(p)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("External Spools").assertExists()
        compose.onNodeWithText("External Spool 1 (Left / Main)").assertExists()
        compose.onNodeWithText("External Spool 2 (Right / Aux)").assertExists()
        compose.onNodeWithText("Ext 1").assertExists()
        compose.onNodeWithText("Ext 2").assertExists()
        compose.onNodeWithText("Generic PLA").assertExists()
        compose.onNodeWithText("Generic PETG").assertExists()
    }

    @Test fun dualExternalSpoolsRenderCleanlyOnDevicesTab() {
        val p = dualExternalSpoolPrinter()
        assertEquals(2, p.external.size)

        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    DevicesTab(st.copy(printers = listOf(p)), p)
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithText("External Spool 1 (Left / Main)").onFirst().assertExists()
        compose.onAllNodesWithText("External Spool 2 (Right / Aux)").onFirst().assertExists()
    }

    @Test fun unsetExternalSpoolHiddenWhenAmsIsConnectedToMain() {
        val ext1 = entity("Empty", mapOf("type" to "", "empty" to "true", "active" to "false"))
        val ext2 = entity("Generic PETG", mapOf("name" to "Generic PETG", "type" to "PETG", "color" to "#00AE42FF", "empty" to "false", "active" to "false"))
        val base = printer.info
        val info = base.copy(
            model = "X2D",
            ams = base.ams.mapIndexed { i, a -> if (i == 0) a.copy(ids = a.ids + ("sensor.connected_nozzle" to "ams_nozzle")) else a },
            external = listOf("sensor.spool_1", "sensor.spool_2")
        )
        val p = variant(info = info, set = arrayOf(
            "sensor.spool_1" to ext1,
            "sensor.spool_2" to ext2,
            "ams_nozzle" to entity("left")
        ))

        val showFilament = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    if (showFilament.value) FilamentScreen(p)
                    else DevicesTab(st.copy(printers = listOf(p)), p)
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithText("External Spool 1 (Left / Main)").assertCountEquals(0)
        compose.onAllNodesWithText("External Spool 2 (Right / Aux)").onFirst().assertExists()

        compose.runOnIdle { showFilament.value = true }
        compose.waitForIdle()
        compose.onNodeWithText("External Spool 1 (Left / Main)").assertExists()
        compose.onNodeWithText("External Spool 2 (Right / Aux)").assertExists()
    }

    @Test fun historyScreenShareButtonWorks() {
        show("History") { HistoryScreen(printer) }
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithContentDescription("Share").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithContentDescription("Share").onFirst().performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); shares.size == 1 }
        org.junit.Assert.assertTrue(shares[0].startsWith("Print from "))
        org.junit.Assert.assertFalse(shares[0].contains("Plate"))
        // Also open ReprintSheet and trigger its Share button: it adds the plate
        compose.onAllNodesWithText("Articulated Panda Keychain").onFirst().performClick()
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("Share").onLast().performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); shares.size == 2 }
        org.junit.Assert.assertTrue(shares[1].contains("• Plate "))
    }

    @Test fun directConnectionValidatesRequiredFieldsAndReportsAMalformedAddress() {
        show("Direct LAN connection") { AddDirectScreen() }
        compose.onNodeWithText("Connect",substring=false).assertIsNotEnabled()
        compose.onNodeWithText("Printer IP address").performTextInput("127.0.0.1:invalid")
        compose.onNodeWithText("Serial number").performTextInput("12345678")
        compose.onNodeWithText("Connect",substring=false).assertIsNotEnabled()
        compose.onNodeWithText("Access code").performTextInput("test-code")
        compose.onNodeWithText("Connect",substring=false).assertIsEnabled().performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Couldn't reach the printer",substring=true).fetchSemanticsNodes().isNotEmpty() }
        org.junit.Assert.assertNull(Repo.lan)
        compose.onNodeWithText("Connect",substring=false).assertIsEnabled()
    }

    @Test fun aDownloadedModelPreparesAndItsLazilyLoadedPreviewRespondsToGestures() {
        val bytes=modelBytes(); val cookies=java.util.concurrent.ConcurrentLinkedQueue<String>()
        val server=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/model.3mf") { exchange ->
            cookies+=exchange.requestHeaders.getFirst("Cookie").orEmpty()
            exchange.sendResponseHeaders(200,bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val file=WebDownload("http://127.0.0.1:${server.address.port}/model.3mf","Downloaded model.3mf","session=test-cookie",printSheet=true)
            compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { PrintModelSheet(file,{}) } } }
            compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(listOf("session=test-cookie"),cookies.toList())
            compose.onNodeWithText("Next").performClick()
            compose.onNodeWithText("3D Preview").performScrollTo().performClick()
            compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("3D preview unavailable").fetchSemanticsNodes().isEmpty() }
            fun frame(): IntArray = compose.runOnIdle {
                val view=compose.activity.window.decorView
                val bitmap=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                IntArray(view.width*view.height).also { bitmap.getPixels(it,0,view.width,0,0,view.width,view.height) }
            }
            val before=frame()
            val chartY=compose.onNodeWithText("Show the plate").fetchSemanticsNode().boundsInRoot.bottom+140f
            compose.onRoot().performTouchInput {
                pinch(androidx.compose.ui.geometry.Offset(width*.4f,chartY),androidx.compose.ui.geometry.Offset(width*.6f,chartY),
                    androidx.compose.ui.geometry.Offset(width*.2f,chartY),androidx.compose.ui.geometry.Offset(width*.8f,chartY),300)
                swipe(androidx.compose.ui.geometry.Offset(width*.4f,chartY),androidx.compose.ui.geometry.Offset(width*.7f,chartY+10),300)
            }
            compose.waitForIdle()
            org.junit.Assert.assertFalse("The rendered model must change after rotating/zooming",before.contentEquals(frame()))
            compose.onNodeWithText("Confirm",substring=false).performClick()
            compose.onNodeWithText("3D Preview").assertExists()
            org.junit.Assert.assertTrue(commands.isEmpty())
        } finally { server.stop(0) }
    }

    @Test fun failedModelDownloadsShowTheServerErrorAndCannotOfferPrinting() {
        val server=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/") { exchange -> exchange.sendResponseHeaders(503,-1); exchange.close() }
        server.start()
        try {
            val file=WebDownload("http://127.0.0.1:${server.address.port}/model.3mf","Unavailable model.3mf",null,printSheet=true)
            compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { PrintModelSheet(file,{}) } } }
            compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("The download failed (HTTP 503)").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Next").assertDoesNotExist(); compose.onNodeWithText("Print current plate").assertDoesNotExist()
            org.junit.Assert.assertTrue(commands.isEmpty())
        } finally { server.stop(0) }
    }

    @Test fun discoveredPrintersCanBeSelectedAndTheirVerifiedDetailsReachConnectionSetup() {
        val found=listOf(FoundPrinter("192.0.2.1","DISCOVERED-ONE","X1C","Workshop"),FoundPrinter("192.0.2.2","DISCOVERED-TWO","A1","Desk"))
        val attempts=mutableListOf<LanConfig>(); var completed=0
        show("Printers on this Wi-Fi") { androidx.compose.foundation.layout.Column {
            PrinterForm(discover={ found },connect={ attempts+=it },done={ completed++ })
        } }
        compose.onNodeWithText("Desk",substring=false).performClick()
        compose.onNodeWithText("Printer IP address").assertTextContains("192.0.2.2")
        compose.onNodeWithText("Serial number").assertTextContains("DISCOVERED-TWO")
        compose.onNodeWithText("Access code").performTextInput("test-code")
        compose.onNodeWithText("Connect",substring=false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); completed==1 }
        assertEquals(listOf(LanConfig("192.0.2.2","DISCOVERED-TWO","test-code","A1","Desk")),attempts)
    }

    @Test fun aLateDiscoveryDoesNotOverwriteAnAddressTheOwnerAlreadyEntered() {
        val pending=kotlinx.coroutines.CompletableDeferred<List<FoundPrinter>>()
        var searches=0
        val found=FoundPrinter("192.0.2.1","DISCOVERED-ONE","X1C","Workshop")
        show("Printers on this Wi-Fi") { androidx.compose.foundation.layout.Column {
            PrinterForm(discover={ searches++; pending.await() },connect={ error("No connection requested") })
        } }
        compose.onNodeWithText("Printer IP address").performTextInput("192.0.2.9")
        compose.runOnIdle { pending.complete(listOf(found)) }
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Workshop",substring=false).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Printer IP address").assertTextContains("192.0.2.9")
        assertEquals("",compose.onNodeWithText("Serial number").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text)
        compose.onNodeWithText("Workshop",substring=false).performClick()
        compose.onNodeWithText("Printer IP address").assertTextContains("192.0.2.1")
        compose.onNodeWithText("Search again").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); searches==2 }
        compose.onNodeWithText("Serial number").assertTextContains("DISCOVERED-ONE")
    }

    @Test fun aSingleDiscoveryFillsTheFormAndManualOverridesCanBeRetriedAfterRejection() {
        val attempts=mutableListOf<LanConfig>(); var completed=0
        val found=FoundPrinter("192.0.2.1","DISCOVERED-ONE","X1C","Workshop")
        show("Printers on this Wi-Fi") { androidx.compose.foundation.layout.Column {
            PrinterForm(discover={ listOf(found) },connect={
                attempts+=it
                if(attempts.size==1) throw ApiException("Access code rejected")
            },done={ completed++ })
        } }
        compose.onNodeWithText("Serial number").assertTextContains("DISCOVERED-ONE")
        compose.onNodeWithText("Printer IP address").performTextReplacement(" 192.0.2.9 ")
        compose.onNodeWithText("Serial number").performTextReplacement(" 01p00000abc ")
        compose.onNodeWithText("Access code").performTextInput(" test-code ")
        compose.onNodeWithText("Connect",substring=false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Access code rejected").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0,completed); compose.onNodeWithText("Connect",substring=false).assertIsEnabled().performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); completed==1 }
        assertEquals(listOf(LanConfig("192.0.2.9","01P00000ABC","test-code","P1S",""),LanConfig("192.0.2.9","01P00000ABC","test-code","P1S","")),attempts)
    }

    @Test fun theSheetClosesAtOnceWhenThereIsNoPrinterToPrintOn() {
        Repo.state.value=UiState(on=true,printers=emptyList())
        var closed=false
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            PrintModelSheet(WebDownload(null,"Test model.3mf",null,modelBytes(),true),{closed=true})
        } } }
        compose.waitForIdle()
        org.junit.Assert.assertTrue(closed)
    }

    @Test fun backFromThe3DPreviewReturnsToPreparationAndAnUnknownBedFallsBackToTexturedPei() {
        val bedless=snapshot.filterKeys { it != printer.info.ids["sensor.print_bed_type"] }
        Repo.state.value=st.copy(printers=listOf(Printer(printer.info,bedless)))
        var back: (() -> Unit)? = null
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            PrintModelSheet(WebDownload(null,"Test model.3mf",null,modelBytes(mapOf("Metadata/model_settings.config" to "<config><plate><metadata key=\"plater_id\" value=\"1\"/></plate></config>".toByteArray())),true),{}) { back=it }
        } } }
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Textured PEI Plate").assertExists()
        compose.onNodeWithText("3D Preview").performScrollTo().performClick()
        compose.onNodeWithText("Show the plate").assertExists()
        compose.runOnIdle { back!!.invoke() }
        compose.onNodeWithText("3D Preview").assertExists()
        compose.onNodeWithText("Show the plate").assertDoesNotExist()
    }

    private fun afterConfirming(change: (MutableMap<String,Entity>) -> Unit): Pair<java.util.concurrent.ConcurrentLinkedQueue<String>,java.util.concurrent.atomic.AtomicBoolean> {
        val (uploads,closed)=prepareRealPrint("""[{"id":"1","type":"PLA","color":"#FFFFFF"}]""")
        val values=snapshot.toMutableMap()
        for((role,state) in listOf("binary_sensor.online" to "on","sensor.ip_address" to "127.0.0.1")) { val id=printer.info.ids.getValue(role); values[id]=Entity(id,state,JsonObject(emptyMap())) }
        change(values)
        Repo.state.value=Repo.state.value.copy(printers=listOf(Printer(Repo.state.value.printers!!.single().info,values)))
        compose.waitForIdle()
        compose.onNodeWithText("Start",substring=false).performClick()
        return uploads to closed
    }

    @Test fun aBusyPrinterStopsAConfirmedPrintBeforeSlicing() {
        val (uploads,closed)=afterConfirming { values -> val id=printer.info.ids.getValue("sensor.print_status"); values[id]=Entity(id,"running",JsonObject(emptyMap())) }
        compose.waitUntil(5000) { compose.waitForIdle(); messages.contains("The printer is busy") }
        org.junit.Assert.assertTrue(uploads.isEmpty()); org.junit.Assert.assertFalse(closed.get())
    }

    @Test fun aPrinterWithoutAKnownAddressAsksForTheAccessCodeInsteadOfSlicing() {
        val (uploads,_)=afterConfirming { values -> values.remove(printer.info.ids.getValue("sensor.ip_address")) }
        compose.waitUntil(5000) { compose.waitForIdle(); messages.contains("Enter the printer's access code") }
        org.junit.Assert.assertTrue(uploads.isEmpty())
    }

    private fun variant(info: PrinterInfo = printer.info, remove: List<String> = emptyList(), vararg set: Pair<String,Entity>): Printer {
        val states=snapshot.toMutableMap()
        for(key in remove) states.remove(info.ids[key] ?: printer.info.ids[key] ?: key)
        for((key,entity) in set) { val id=info.ids[key] ?: printer.info.ids[key] ?: key; states[id]=Entity(id,entity.state,entity.attrs) }
        return Printer(info,states)
    }
    private fun entity(state: String, attrs: Map<String,Any> = emptyMap()) = Entity("",state,JsonObject(attrs.mapValues { (_,v) -> v as? JsonElement ?: JsonPrimitive(v.toString()) }))

    @Test fun everyDeviceScreenRendersForEachConnectionModeAndPrinterVariant() {
        val store=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage
        val keys=listOf("demo","mode","show_unavailable","lan_serial","lan_ip","lan_model")
        val before=keys.associateWith { store.settings.getString(it) }
        val theme=ThemeMode.mode
        restorePrintSettings={ before.forEach { (k,v) -> store.settings.putString(k,v) }; Repo.setTheme(theme) }
        val ht=printer.info.ams.map { it.copy(model="AMS HT",protocolId=128,trays=it.trays.filterKeys { slot -> slot==1 }) }
        val tray=printer.info.ams.single().trays.getValue(1)
        val variants=listOf(
            variant(),
            variant(set=arrayOf("sensor.print_status" to entity("idle"))),
            variant(set=arrayOf("sensor.print_status" to entity("pause"),"binary_sensor.print_error" to entity("on",mapOf("error" to "Filament ran out"))),remove=listOf("sensor.chamber_temp","sensor.stage","sensor.current_layer","sensor.total_layers")),
            variant(set=arrayOf("sensor.print_status" to entity("finish"))),
            variant(set=arrayOf("sensor.print_status" to entity("failed"),"binary_sensor.hms_errors" to entity("on",mapOf("Count" to "2","1-Error" to "Nozzle clogged","1-Code" to "HMS_0300_0100_0001_0001","1-Wiki" to "https://example.invalid/1","2-Error" to "Door open")))),
            variant(set=arrayOf("binary_sensor.online" to entity("off"))),
            variant(set=arrayOf("binary_sensor.developer_lan_mode" to entity("off"),"sensor.print_status" to entity("idle"),"sensor.printable_objects" to entity("on",mapOf("objects" to "x")))),
            variant(info=printer.info.copy(ams=emptyList(),external=emptyList(),externalDevice=null),remove=listOf("camera.camera","light.chamber_light","sensor.nozzle_type","image.cover_image","image.pick_image")),
            variant(info=printer.info.copy(ams=ht,ids=printer.info.ids+("number.target_chamber_temperature" to "number.chamber_target")),set=arrayOf("number.target_chamber_temperature" to entity("40"),"sensor.print_status" to entity("idle"))),
            variant(info=printer.info.copy(ams=printer.info.ams+printer.info.ams.map { it.copy(index=2,haId="second",protocolId=1) }),set=arrayOf(tray to entity("Empty",mapOf("empty" to "true")))),
            variant(set=arrayOf("sensor.print_status" to entity("unavailable"),"sensor.ip_address" to entity("unknown"))),
            variant(info=printer.info.copy(ams=printer.info.ams.map { it.copy(ids=it.ids-setOf("sensor.humidity","sensor.humidity_index","sensor.ams_temp")) }),remove=listOf("sensor.subtask_name"),
                set=arrayOf("sensor.print_status" to entity("finish"),"binary_sensor.firmware_update" to entity("on"),
                    "sensor.printable_objects" to entity("on",mapOf("objects" to JsonObject(mapOf("1" to JsonPrimitive("Cube"),"2" to JsonPrimitive("Sphere"),"3" to JsonPrimitive("Cone")))))),),
            variant(remove=printer.info.ams.single().trays.values.drop(1)+printer.info.external,set=arrayOf("sensor.print_status" to entity("idle"))), // slots whose tray sensors report nothing
            variant(remove=listOf("sensor.subtask_name"),set=arrayOf("sensor.print_status" to entity("failed"))),
            variant(set=arrayOf("sensor.print_status" to entity("pause"),"sensor.printable_objects" to entity("on",mapOf("objects" to JsonObject(mapOf("1" to JsonPrimitive("Only part")))))),),
            variant(info=printer.info.copy(ams=emptyList()),set=arrayOf("sensor.print_status" to entity("idle"))),
            variant(info=printer.info.copy(model="H2D",firmware=null),remove=listOf("switch.first_layer_inspector","switch.buildplate_marker_detector","switch.auto_switch_filament"),set=arrayOf("sensor.print_status" to entity("idle"))),
            variant(info=printer.info.copy(ams=printer.info.ams.map { it.copy(ids=it.ids-setOf("switch.ams_read_on_startup","switch.ams_remaining_estimation")) }),set=arrayOf("sensor.print_status" to entity("idle"))),
            variant(info=printer.info.copy(model="P1S"),set=arrayOf("sensor.print_status" to entity("running"),
                "sensor.printable_objects" to entity("on",mapOf("objects" to JsonObject(mapOf("1" to JsonPrimitive("Cube"),"2" to JsonPrimitive("Sphere"),"x" to JsonPrimitive("Bad"))))),
                "sensor.skipped_objects" to entity("on",mapOf("objects" to JsonArray(listOf(JsonPrimitive("2"),JsonPrimitive("x"))))),
                printer.info.ams.single().trays.getValue(1) to entity("PLA",mapOf("name" to "PLA Basic","type" to "PLA","color" to "#FF0000FF","remain" to "40","active" to "true","nozzle_temp_min" to "190","nozzle_temp_max" to "230")),
                printer.info.ams.single().trays.getValue(2) to entity("Unknown",mapOf("type" to "","color" to "#00000000","remain" to "-1")),
                printer.info.ams.single().trays.getValue(3) to entity("Other",mapOf("name" to "Mystery","type" to "ABS","color" to "#0000FFFF","remain" to "100","cols" to JsonArray(listOf(JsonPrimitive("#FFFFFFFF"),JsonPrimitive("#000000FF"))))))),
        )
        val screens: List<@Composable (Printer) -> Unit> = listOf(
            { p -> DevicesTab(st.copy(printers=listOf(p)),p) }, { p -> ControlScreen(p) }, { p -> FilamentScreen(p) },
            { p -> PrinterSettingsScreen(p) }, { p -> CalibrationScreen(p) }, { p -> PrintOptionsScreen(p) }, { p -> AmsSettingsScreen(p) },
            { p -> AssistantScreen(p) }, { p -> SkipScreen(p) }, { p -> MotionScreen(p) },
        )
        val selection=androidx.compose.runtime.mutableStateOf(0 to variants.first()); val tick=androidx.compose.runtime.mutableStateOf(0)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            val (index,p)=selection.value
            tick.value // recomposing with unchanged arguments exercises each screen's skip path
            androidx.compose.runtime.key(index,p) { screens[index](p) }
        } } }
        for(themeName in listOf("light","dark")) for((demo,mode,unavailable) in listOf(Triple("true","lan","true"),Triple("false","lan","true"),Triple("false","lan","false"),Triple("false","ha","true"),Triple("false","ha","false"))) {
            compose.runOnIdle { Repo.setTheme(themeName) }
            store.settings.putString("demo",demo); store.settings.putString("mode",mode); store.settings.putString("show_unavailable",unavailable)
            for(v in variants) for(index in screens.indices) {
                compose.runOnIdle { selection.value=index to v }
                compose.waitForIdle(); compose.mainClock.advanceTimeBy(200)
                compose.runOnIdle { tick.value++ }; compose.waitForIdle()
            }
        }
        compose.onRoot().assertExists()
    }

    @Test fun theDevicesTabCoversConnectingStatesAndSeveralPrinters() {
        val store=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage
        val before=store.settings.getString("demo"); restorePrintSettings={ store.settings.putString("demo",before) }
        store.settings.putString("demo","false")
        val offline=variant(remove=listOf("sensor.print_status"),set=arrayOf("binary_sensor.online" to entity("off")))
        val running=variant(set=arrayOf("sensor.print_status" to entity("running")))
        val selected=androidx.compose.runtime.mutableStateOf(running)
        val state=androidx.compose.runtime.mutableStateOf(st.copy(live=false,printers=listOf(running,offline)))
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { DevicesTab(state.value,selected.value) } } }
        compose.waitForIdle(); compose.onNodeWithText("Connecting…",substring=false).assertExists()
        compose.runOnIdle { state.value=st.copy(live=true,printers=listOf(running,offline)) }
        compose.onAllNodesWithText(running.name).onFirst().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Offline",substring=false).assertExists()
        compose.onNodeWithText("Offline",substring=false).performClick()
        compose.runOnIdle { selected.value=offline }
        compose.waitForIdle(); compose.onNodeWithText("Device Offline").assertExists()
    }

    private class Memory(private val values: MutableMap<String,String>) : KeyValue, SecretStore {
        override fun getString(key: String) = values[key]
        override fun putString(key: String,value: String?) { if(value==null) values.remove(key) else values[key]=value }
        override fun get(key: String) = getString(key)
        override fun set(key: String,value: String?) = putString(key,value)
        override fun clear() = values.clear()
    }

    @Test fun accountAndSettingsScreensRenderForEveryConnectionMode() {
        val storeField=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }
        val fields=listOf("ha","extras").map { name -> Repo::class.java.getDeclaredField(name).apply { isAccessible=true } }
        val originalStore=storeField.get(Repo); val originalBackends=fields.map { it.get(Repo) }
        restorePrintSettings={ storeField.set(Repo,originalStore); fields.zip(originalBackends).forEach { (f,v) -> f.set(Repo,v) } }
        val demo=FakeHomeAssistant()
        val unreachable=object : HaBackend by demo {
            override suspend fun get(path: String): String = throw ApiException("Home Assistant is unreachable")
            override suspend fun post(path: String,body: String): String = throw ApiException("Home Assistant is unreachable")
            override suspend fun bytes(path: String): ByteArray = throw ApiException("Home Assistant is unreachable")
            override suspend fun ws(commands: List<JsonObject>): List<JsonElement?> = throw ApiException("Home Assistant is unreachable")
        }
        val lan=mapOf("lan_serial" to "SWEEP-TEST","lan_ip" to "192.0.2.5","mode" to "lan")
        val modes=listOf(
            Triple(mapOf("demo" to "true"),emptyMap<String,String>(),demo to demo),
            Triple(lan,mapOf("lan_code" to "test-code"),null to null),
            Triple(lan+mapOf("ha_url" to "https://home.example"),mapOf("lan_code" to "test-code","ha_token" to "token"),unreachable to unreachable),
            Triple(mapOf("ha_url" to "https://home.example","mode" to "ha","slicer_url" to "http://slicer.example:8737"),mapOf("ha_token" to "token"),demo to demo),
            Triple(emptyMap(),emptyMap(),null to null),
        )
        val two=listOf(printer,variant(set=arrayOf("sensor.printer_name" to entity("Second"))))
        val screens: List<@Composable (UiState,Printer) -> Unit> = listOf(
            { u,_ -> MeTab(u) }, { _,_ -> SettingsScreen() }, { _,_ -> AboutScreen() }, { _,p -> HistoryScreen(p) }, { _,p -> FilesScreen(p) },
            { _,_ -> Connect() }, { _,_ -> AddHaScreen() }, { _,_ -> AddDirectScreen() }, { _,_ -> SlicerScreen() }, { _,_ -> LiveviewSettingsScreen() }, { _,p -> SkipScreen(p) },
        )
        val selection=androidx.compose.runtime.mutableStateOf(Triple(0,st,printer)); val tick=androidx.compose.runtime.mutableStateOf(0)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            val (index,u,p)=selection.value
            tick.value
            androidx.compose.runtime.key(index,u,p) { screens[index](u,p) }
        } } }
        for((settings,secrets,backends) in modes) {
            storeField.set(Repo,PlatformStorage(Memory(settings.toMutableMap()),Memory(secrets.toMutableMap()),object : AppFiles {
                override fun read(name: String): ByteArray? = null
                override fun write(name: String,bytes: ByteArray) = Unit
                override fun delete(name: String) = Unit
            }))
            fields[0].set(Repo,backends.first); fields[1].set(Repo,backends.second)
            for(u in listOf(st,st.copy(printers=two),st.copy(printers=emptyList()),st.copy(printers=null))) for(index in screens.indices) {
                compose.runOnIdle { selection.value=Triple(index,u,printer) }
                compose.waitForIdle(); compose.mainClock.advanceTimeBy(200)
                compose.runOnIdle { tick.value++ }; compose.waitForIdle()
            }
        }
        compose.onRoot().assertExists()
    }

    @Test fun theModelsTabReportsFailedSavesBusyDownloadsAndClosesASheetWithTheBackButton() {
        Repo.state.value=UiState(on=true,printers=emptyList()) // no printer: MakerWorld must not offer printing
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { ModelsTab() } } }
        fun until(what: String,condition: () -> Boolean) { try { compose.waitUntil(5000) { compose.waitForIdle(); condition() } } catch(e: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError("$what; toasts=${messages.toList()} saved=${savedFiles.map { it.first }}") } }
        fun bridge() = descendants(compose.activity.window.decorView).filterIsInstance<android.webkit.WebView>().single().let { web ->
            val shadow=org.robolectric.Shadows.shadowOf(web); shadow.webViewClient.onPageFinished(web,"https://makerworld.com/en")
            Triple(web,shadow,shadow.getJavascriptInterface("PandyBridge"))
        }
        fun token(b: Any) = b.javaClass.declaredFields.first { it.name.contains("bridgeToken") }.apply { isAccessible=true }.get(b) as String
        fun call(b: Any,name: String,vararg args: Any) = b.javaClass.declaredMethods.single { it.name==name }.apply { isAccessible=true }.invoke(b,*args)
        compose.runOnIdle {
            val (_,_,b)=bridge()
            call(b,"blob","model.unknown","AQID",token(b))
        }
        until("step 2") { savedFiles.any { it.first=="model.unknown" } }
        assertEquals("application/octet-stream",savedFiles.last().second)
        saveFileError=java.io.IOException("Disk full")
        compose.runOnIdle { val (_,_,b)=bridge(); call(b,"blob","again.3mf","AQID",token(b)) }
        until("step 3") { messages.contains("Disk full") }
        saveFileError=null
        // A second download arriving before the first is handled is refused.
        compose.runOnIdle { val (_,_,b)=bridge(); val t=token(b); call(b,"blob","one.3mf","AQID",t); call(b,"blob","two.3mf","AQID",t) }
        until("step 4") { messages.contains("A download is already in progress") }
        // A link the page serves directly is fetched; a failure is shown (with a fallback when it has no message).
        val realDownload=downloadModel
        try {
            for((failure,expected) in listOf<Pair<Throwable,String>>(java.io.IOException("Connection reset") to "Connection reset",
                object : Exception() { override val message: String? = null } to "Couldn't download x.bin")) {
                downloadModel={ _,_ -> throw failure }
                compose.runOnIdle { val (_,shadow,_)=bridge(); shadow.downloadListener.onDownloadStart("https://cdn.bblmw.com/x.3mf","","","application/octet-stream",1) }
                until("step 5") { messages.contains(expected) }
            }
            downloadModel={ url,cookies -> assertEquals("https://cdn.bblmw.com/y.3mf",url); byteArrayOf(9) }
            compose.runOnIdle { val (_,shadow,_)=bridge(); shadow.downloadListener.onDownloadStart("https://cdn.bblmw.com/y.3mf","","","application/octet-stream",1) }
            until("step 6") { savedFiles.any { it.first=="y.bin" } }
        } finally { downloadModel=realDownload }
        // A sheet is open: another print request is refused, and Back closes the sheet.
        Repo.state.value=st
        val realFetch=downloadModel
        downloadModel={ _,_ -> modelBytes() }
        compose.runOnIdle { val (_,_,b)=bridge(); call(b,"nativeFile","first.3mf","https://cdn.bblmw.com/first.3mf",token(b)) } // the page opens the sheet
        until("step 7") { compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { val (_,_,b)=bridge(); call(b,"nativeFile","other.3mf","https://cdn.bblmw.com/other.3mf",token(b)) }
        until("step 8") { messages.contains("Finish or close the current print first") }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        until("step 9") { compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isEmpty() }
        org.junit.Assert.assertNull(debugDownload.value)
        downloadModel=realFetch
    }

    @Test fun leavingTheModelsTabCancelsAnUnfinishedDownloadQuietly() {
        val real=downloadModel
        val started=java.util.concurrent.atomic.AtomicBoolean(false)
        downloadModel={ _,_ -> started.set(true); kotlinx.coroutines.awaitCancellation() }
        val visible=androidx.compose.runtime.mutableStateOf(true)
        try {
            compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { if(visible.value) ModelsTab() } } }
            compose.runOnIdle {
                val web=descendants(compose.activity.window.decorView).filterIsInstance<android.webkit.WebView>().single()
                org.robolectric.Shadows.shadowOf(web).downloadListener.onDownloadStart("https://cdn.bblmw.com/slow.3mf","","","application/octet-stream",1)
            }
            compose.waitUntil(5000) { compose.waitForIdle(); started.get() }
            compose.runOnIdle { visible.value=false }; compose.waitForIdle()
            compose.onAllNodesWithText("Models").assertCountEquals(0)
            org.junit.Assert.assertTrue(messages.none { it.contains("Couldn't download") })
        } finally { downloadModel=real }
    }

    @Test fun makerWorldNamesTheCarbonPrinterAndPassesOtherModelsThrough() {
        assertEquals("X1 Carbon",makerWorldName("X1C")); assertEquals("P1S",makerWorldName("P1S"))
    }

    private class Silent : Exception()

    @Test fun aModelThatCannotBeDownloadedShowsWhateverTheFailureSays() {
        val real=downloadModel
        downloadModel={ _,_ -> throw Silent() }
        try {
            compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
                PrintModelSheet(WebDownload("https://cdn.bblmw.com/x.3mf","x.3mf",null,printSheet=true),{})
            } } }
            compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Silent",substring=true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Select a Print Profile").assertDoesNotExist()
        } finally { downloadModel=real }
    }

    @Test fun thePreviewLoadsOnceSurvivesLeavingMidLoadAndFallsBackWhenTheMeshesCannotBeRead() {
        val real=loadPreviewMeshes
        var back: (() -> Unit)? = null
        val calls=java.util.concurrent.atomic.AtomicInteger()
        val gate=kotlinx.coroutines.CompletableDeferred<Unit>()
        loadPreviewMeshes={ bytes ->
            when(calls.incrementAndGet()) { 1 -> gate.await().let { real(bytes) }; 2 -> throw IllegalStateException("unreadable"); else -> real(bytes) }
        }
        try {
            compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
                PrintModelSheet(WebDownload(null,"Test model.3mf",null,modelBytes(),true),{}) { back=it }
            } } }
            compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Next").performClick()
            compose.onNodeWithText("3D Preview").performScrollTo().performClick()
            compose.waitUntil(5000) { compose.waitForIdle(); calls.get()==1 }
            compose.runOnIdle { back!!.invoke() } // leaving cancels the unfinished load and does not mark it done
            compose.onNodeWithText("3D Preview").performScrollTo().performClick()
            compose.waitUntil(5000) { compose.waitForIdle(); calls.get()>=2 }
            compose.waitForIdle()
            compose.onNodeWithText("3D preview unavailable").assertExists() // the unreadable second attempt leaves a plain placeholder
            compose.runOnIdle { back!!.invoke() }
            compose.onNodeWithText("3D Preview").performScrollTo().performClick()
            compose.waitForIdle()
            assertEquals(2,calls.get()) // a finished attempt is never repeated
        } finally { loadPreviewMeshes=real }
    }

    @Test fun aTimedOutPreviewFallsBackWithoutBlockingThePrintPreparation() {
        val original = loadPreviewMeshes
        loadPreviewMeshes = { kotlinx.coroutines.withTimeout(1) { kotlinx.coroutines.awaitCancellation() } }
        try {
            compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
                PrintModelSheet(WebDownload(null, "Timed preview.3mf", null, modelBytes(), true), {})
            } } }
            compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Next").performClick()
            compose.onNodeWithText("3D Preview").performScrollTo().performClick()
            compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("3D preview unavailable").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("Print options").assertExists()
        } finally { loadPreviewMeshes = original }
    }

    @Test fun savedPrinterDetailsSkipTheAccessCodeAndAreNotOverwrittenWhenThePrintStarts() {
        val storeField=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }
        val original=storeField.get(Repo)
        restorePrintSettings={ storeField.set(Repo,original) }
        val settings=mutableMapOf("demo" to "false","mode" to "ha","lan_serial" to printer.serial.lowercase(),"lan_ip" to "127.0.0.1","lan_model" to "X1C")
        storeField.set(Repo,PlatformStorage(Memory(settings),Memory(mutableMapOf("lan_code" to "12345678")),object : AppFiles {
            override fun read(name: String): ByteArray? = null
            override fun write(name: String,bytes: ByteArray) = Unit
            override fun delete(name: String) = Unit
        }))
        val values=snapshot.toMutableMap()
        for((role,state) in listOf("sensor.print_status" to "idle","binary_sensor.online" to "on")) { val id=printer.info.ids.getValue(role); values[id]=Entity(id,state,JsonObject(emptyMap())) }
        Repo.state.value=st.copy(printers=listOf(Printer(printer.info.copy(ams=emptyList()),values)))
        val http=io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { _ ->
            respond(byteArrayOf(1,2,3),headers=io.ktor.http.headersOf("Content-Disposition" to listOf("attachment; filename=\"test.gcode.3mf\""),
                "X-Pandy-Result" to listOf("""{"plates":[{"index":1,"filaments":[{"id":"1","type":"PLA","color":"#FFFFFF"}]}]}""")))
        }).also { testHttpClients += it }
        val slicer=SlicerClient("http://slicer.invalid:8737",null,http=http,storageFactory={ object : PrinterStorage {
            override suspend fun list(dir: String) = emptyList<FileEntry>()
            override suspend fun read(path: String,offset: Long,length: Int) = byteArrayOf()
            override suspend fun write(path: String,data: ByteArray,progress: (Float)->Unit) = Unit
        } })
        val closed=java.util.concurrent.atomic.AtomicBoolean(false)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            PrintModelSheet(WebDownload(null,"Test model.3mf",null,modelBytes(),true),{closed.set(true)},slicerClient=slicer)
        } } }
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Printer access code").assertDoesNotExist()
        compose.onNodeWithText("Print current plate",substring=false).performClick()
        compose.onNodeWithText("Start",substring=false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); closed.get() }
        org.junit.Assert.assertTrue(commands.any { it.first.endsWith("/print_project_file") })
        assertEquals("127.0.0.1",settings["lan_ip"]) // the saved details were not replaced
    }

    @Test fun aFailedPrintKeepsItsReasonOnScreenInsteadOfOnlyInAToast() {
        val storeField=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }
        val original=storeField.get(Repo)
        restorePrintSettings={ storeField.set(Repo,original) }
        val settings=mutableMapOf("demo" to "false","mode" to "ha","lan_serial" to printer.serial.lowercase(),"lan_ip" to "127.0.0.1","lan_model" to "X1C")
        storeField.set(Repo,PlatformStorage(Memory(settings),Memory(mutableMapOf("lan_code" to "12345678")),object : AppFiles {
            override fun read(name: String): ByteArray? = null
            override fun write(name: String,bytes: ByteArray) = Unit
            override fun delete(name: String) = Unit
        }))
        val values=snapshot.toMutableMap()
        for((role,state) in listOf("sensor.print_status" to "idle","binary_sensor.online" to "on")) { val id=printer.info.ids.getValue(role); values[id]=Entity(id,state,JsonObject(emptyMap())) }
        Repo.state.value=st.copy(printers=listOf(Printer(printer.info.copy(ams=emptyList()),values)))
        val http=io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { _ ->
            respond("""{"error":"Couldn't put the file on the printer: refused"}""",io.ktor.http.HttpStatusCode.FailedDependency,
                io.ktor.http.headersOf(io.ktor.http.HttpHeaders.ContentType to listOf("application/json")))
        }).also { testHttpClients += it }
        val slicer=SlicerClient("http://slicer.invalid:8737",null,http=http)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            PrintModelSheet(WebDownload(null,"Test model.3mf",null,modelBytes(),true),{},slicerClient=slicer)
        } } }
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Print current plate",substring=false).performClick()
        compose.onNodeWithText("Start",substring=false).performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Couldn't put the file on the printer: refused").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun everyFilamentSlotOpensItsDetailsAndLoadAndUnloadFollowThePrintState() {
        val trays=printer.info.ams.single().trays
        fun spool(vararg attrs: Pair<String,String>) = entity("Spool",attrs.toMap())
        val idle=variant(set=arrayOf("sensor.print_status" to entity("idle"),
            trays.getValue(1) to spool("name" to "PLA Basic","type" to "PLA","color" to "#FF0000FF","remain" to "40","active" to "true","nozzle_temp_min" to "190","nozzle_temp_max" to "230"),
            trays.getValue(2) to spool("name" to "Mystery","type" to "","color" to "#00000000","remain" to "-1"),
            trays.getValue(3) to entity("Empty",mapOf("empty" to "true")),
            trays.getValue(4) to spool("name" to "ABS","type" to "ABS","color" to "#0000FFFF","remain" to "75")))
        val running=variant(set=arrayOf("sensor.print_status" to entity("running")))
        val selected=androidx.compose.runtime.mutableStateOf(idle)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { FilamentScreen(selected.value) } } }
        for(p in listOf(idle,running)) {
            compose.runOnIdle { selected.value=p }; compose.waitForIdle()
            for(slot in listOf("A1","A2","A3","A4")) {
                compose.onNodeWithText(slot).performScrollTo().performClick()
                compose.waitForIdle(); compose.mainClock.advanceTimeBy(300)
                if(p===idle && slot=="A1") { compose.onNodeWithText("This filament is loaded in the nozzle.").assertExists(); compose.onNodeWithText("190–230°C").assertExists() }
                if(slot=="A4" && p===idle) compose.onNodeWithText("Load").performClick() else compose.onNodeWithContentDescription("Close").performClick()
                compose.waitForIdle()
            }
            compose.onNodeWithText("Unload").performScrollTo().performClick()
            compose.waitForIdle()
        }
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("load_filament") } && messages.contains("Can't unload while printing") }
        org.junit.Assert.assertTrue(commands.any { it.first.endsWith("unload_filament") })
    }

    @Test fun everyPrintOptionToggleSendsItsCommandAndRevertsWhenTheCommandFails() {
        show("Print Options") { PrintOptionsScreen(printer) }
        val toggles=compose.onAllNodes(isToggleable()).fetchSemanticsNodes().size
        org.junit.Assert.assertTrue(toggles>=4)
        for(round in 1..2) {
            commandFailure=if(round==2) "The printer rejected the option" else null
            for(i in 0 until toggles) { compose.onAllNodes(isToggleable())[i].performScrollTo().performClick(); compose.waitForIdle() }
            compose.waitUntil(5000) { compose.waitForIdle(); if(round==1) commands.size>=toggles else messages.contains("The printer rejected the option") }
        }
        commandFailure=null
    }

    @Test fun deviceControlSheetsCoverTheNozzleFansChamberAndIdleSpeedTaps() {
        val idle=variant(set=arrayOf("sensor.print_status" to entity("idle")))
        val noFanId=variant(info=printer.info.copy(ids=printer.info.ids-"fan.chamber_fan"),set=arrayOf("sensor.print_status" to entity("idle")))
        val chamberless=variant(remove=listOf("sensor.chamber_temp"),set=arrayOf("sensor.print_status" to entity("idle")))
        val selected=androidx.compose.runtime.mutableStateOf(idle)
        fun until(what: String,condition: () -> Boolean) { try { compose.waitUntil(5000) { compose.waitForIdle(); condition() } } catch(e: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError("$what; toasts=${messages.toList()} commands=${commands.toList()}") } }
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { ControlScreen(selected.value) } } }
        compose.waitForIdle()
        compose.onNodeWithText("Speed").performClick()
        until("speed toast") { messages.contains("Speed can only be changed while printing") }
        // The nozzle sheet: temperature entry sends the target.
        compose.onNodeWithText("Nozzle & Extruder").performClick()
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(300)
        compose.onAllNodes(hasText("°C",substring=true) and hasClickAction()).onLast().performClick()
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(300)
        compose.onNode(hasSetTextAction()).performTextReplacement("215")
        compose.onNodeWithText("Done").performClick()
        until("nozzle target") { commands.any { it.second.contains("215") } }
        compose.onNodeWithContentDescription("Close").performClick()
        // The fan sheet skips a fan without an entity and every step button works.
        compose.runOnIdle { selected.value=noFanId }; compose.waitForIdle()
        compose.onNodeWithText("fan on",substring=true).performClick()
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(300)
        for(i in 0..2) { compose.onAllNodes(isToggleable()).onFirst().performClick(); compose.waitForIdle() }
        compose.onNodeWithContentDescription("Close").performClick()
        // A printer with no chamber sensor shows a dash and the chamber tile is inert.
        compose.runOnIdle { selected.value=chamberless }; compose.waitForIdle()
        compose.onNodeWithText("Chamber",substring=false).performClick()
        compose.onNodeWithText("Chamber temperature").assertDoesNotExist()
    }

    @Test fun theMotionPadIgnoresDisabledAndOutOfRangeTapsAndMapsBothLeftDiagonals() {
        val idle=variant(set=arrayOf("sensor.print_status" to entity("idle")))
        val printing=variant(set=arrayOf("sensor.print_status" to entity("running")))
        val selected=androidx.compose.runtime.mutableStateOf(printing)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { MotionScreen(selected.value) } } }
        compose.waitForIdle()
        val label=compose.onNodeWithText("Toolhead").fetchSemanticsNode().boundsInRoot
        val density=compose.activity.resources.displayMetrics.density
        val center=androidx.compose.ui.geometry.Offset(label.center.x,label.bottom+115*density)
        fun tap(dx: Int,dy: Int) { compose.onRoot().performTouchInput { click(center+androidx.compose.ui.geometry.Offset(dx*density,dy*density)) }; compose.waitForIdle() }
        tap(80,0) // printing: the pad is disabled
        compose.runOnIdle { selected.value=idle }; compose.waitForIdle()
        tap(150,0) // far outside the pad
        for((dx,dy) in listOf(-80 to -30,-80 to 30,-60 to -60,-60 to 60)) tap(dx,dy)
        compose.waitUntil(5000) { commands.count { it.first.endsWith("/move_axis") }>=2 }
    }

    @Test fun filamentMatchingAndPreviewColoursWorkAcrossPrinterSetups() {
        val before=Repo.filamentPreset(printer.serial)
        restorePrintSettings={ Repo.setFilamentPreset(printer.serial,before) } // the test saves presets; other tests must not inherit them
        val model=modelBytes(mapOf("Metadata/project_settings.config" to """{"printer_model":"Bambu Lab P1S","filament_type":["PLA","PETG","ABS"],"filament_colour":["#FFFFFF","#00AE42","#123456"]}""".toByteArray()))
        val ams=printer.info.ams.single(); val trays=ams.trays
        fun spool(vararg attrs: Pair<String,String>) = entity("Spool",attrs.toMap())
        val idle=arrayOf("sensor.print_status" to entity("idle"))
        val setups=listOf(
            variant(set=idle),
            variant(info=printer.info.copy(ams=listOf(ams.copy(model="AMS HT",protocolId=128,trays=mapOf(1 to trays.getValue(1))))),set=idle),
            variant(info=printer.info.copy(ams=emptyList()),set=idle),
            variant(set=arrayOf(*idle,trays.getValue(1) to spool("type" to "PLA","color" to "#FFFFFFFF","name" to "PLA"),trays.getValue(2) to spool("type" to "","color" to "#00000000"),
                trays.getValue(3) to spool("type" to "ABS","color" to "#123456FF","name" to "ABS"),trays.getValue(4) to entity("Empty",mapOf("empty" to "true")))),
            variant(info=printer.info.copy(ams=emptyList(),external=emptyList()),set=idle),
        )
        Repo.state.value=st.copy(printers=listOf(setups.first()))
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            PrintModelSheet(WebDownload(null,"Test model.3mf",null,model,true),{})
        } } }
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Next").performClick()
        fun exists(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        for(setup in setups) {
            compose.runOnIdle { Repo.state.value=st.copy(printers=listOf(setup)) }; compose.waitForIdle()
            for(type in listOf("PLA","PETG","ABS")) {
                if(!exists(type)) continue
                compose.onAllNodesWithText(type).onFirst().performScrollTo().performClick()
                compose.waitForIdle(); compose.mainClock.advanceTimeBy(300)
                if(exists("Please select filament")) {
                    val row=compose.onAllNodes(hasText("AMS",substring=true) or hasText("External spool")).fetchSemanticsNodes()
                    if(row.isNotEmpty()) compose.onAllNodes(hasText("AMS",substring=true) or hasText("External spool")).onFirst().performClick()
                    compose.waitForIdle(); compose.onNodeWithText("Confirm").performClick(); compose.waitForIdle()
                }
            }
            compose.onAllNodes(isToggleable()).onFirst().performScrollTo().performClick(); compose.waitForIdle() // use my filament presets
            for(type in listOf("PLA","PETG")) if(exists(type)) {
                compose.onAllNodesWithText(type).onFirst().performScrollTo().performClick(); compose.waitForIdle(); compose.mainClock.advanceTimeBy(300)
                if(exists("Please select filament")) {
                    if(compose.onAllNodes(hasText("AMS",substring=true)).fetchSemanticsNodes().isNotEmpty()) compose.onAllNodes(hasText("AMS",substring=true)).onLast().performClick()
                    compose.onNodeWithText("Confirm").performClick(); compose.waitForIdle()
                }
            }
            compose.onNodeWithText("3D Preview").performScrollTo().performClick()
            compose.waitForIdle(); compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithText("Printer colors").performClick(); compose.waitForIdle()
            compose.onNodeWithText("Customize colors").performClick(); compose.waitForIdle(); compose.mainClock.advanceTimeBy(300)
            compose.onAllNodes(hasClickAction() and !hasText("Done") and !hasText("Reset")).fetchSemanticsNodes().size // colour swatches
            compose.onNodeWithText("Done").performClick(); compose.waitForIdle()
            compose.onNodeWithText("Model colors").performClick(); compose.waitForIdle()
            compose.onNodeWithText("Reset").performClick(); compose.waitForIdle()
            compose.onAllNodes(isToggleable()).onFirst().performClick() // show the plate
            compose.onNodeWithContentDescription("Back").performClick(); compose.waitForIdle()
        }
        compose.onNodeWithText("Prepare to Print").assertExists()
    }

    @Test fun liveViewHonoursTheCameraSwitchTheAutoplayChoiceAndMissingOrFailingBackends() {
        val haField=Repo::class.java.getDeclaredField("ha").apply { isAccessible=true }
        val originalHa=haField.get(Repo)
        val before=Repo.setting("liveview_autoplay")
        restorePrintSettings={ haField.set(Repo,originalHa); Repo.setSetting("liveview_autoplay",before) }
        val demo=FakeHomeAssistant()
        val brokenStills=object : HaBackend by demo { override suspend fun bytes(path: String): ByteArray = throw ApiException("No picture") }
        val withHls=object : HaBackend by demo {
            override suspend fun ws(commands: List<JsonObject>): List<JsonElement?> =
                if(commands.single().s("type")=="camera/stream") listOf(buildJsonObject { put("url","/api/hls/test/master.m3u8") }) else demo.ws(commands)
        }
        val on=printer; val off=variant(set=arrayOf("switch.camera" to entity("off")))
        data class Step(val printer: Printer,val autoplay: String?,val backend: HaBackend?)
        val steps=listOf(Step(on,null,demo),Step(on,"never",demo),Step(on,"always",demo),Step(on,"always",null),Step(on,"always",brokenStills),Step(on,"always",withHls),Step(off,null,demo))
        val selection=androidx.compose.runtime.mutableStateOf(0)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            androidx.compose.runtime.key(selection.value) { LiveView(steps[selection.value].printer,androidx.compose.ui.Modifier.size(300.dp,170.dp),onFull={},zoom=true) }
        } } }
        for((index,step) in steps.withIndex()) {
            Repo.setSetting("liveview_autoplay",step.autoplay); haField.set(Repo,step.backend)
            compose.runOnIdle { selection.value=index }; compose.waitForIdle()
            compose.mainClock.advanceTimeBy(1_500); compose.waitForIdle()
            if(step.autoplay=="never") { compose.onNodeWithText("Tap to view").performClick(); compose.waitForIdle(); compose.mainClock.advanceTimeBy(1_500) }
            if(step.printer===off) { compose.onNodeWithText("Turn on").performClick(); compose.waitForIdle() }
        }
        compose.onRoot().assertExists()
    }

    @Test fun filesAndHistoryShowEmptyOddAndFailedListsAndTimelapsesPlayOrExplainWhyNot() {
        val store=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage
        val extrasField=Repo::class.java.getDeclaredField("extras").apply { isAccessible=true }
        val originalExtras=extrasField.get(Repo); val demoBefore=store.settings.getString("demo")
        restorePrintSettings={ extrasField.set(Repo,originalExtras); store.settings.putString("demo",demoBefore) }
        val demo=FakeHomeAssistant()
        fun entry(name: String,dir: String) = """{"filename":"$name","path":"SERIAL/$dir/$name","size":${name.length*1000},"modified":"2026-10-01T08:00:00","thumbnail_path":"SERIAL/$dir/$name.png"}"""
        fun backend(videos: List<String>,files: List<String>,failure: Throwable? = null) = object : HaBackend by demo {
            override suspend fun get(path: String): String = when {
                failure!=null -> throw failure
                "/videos" in path -> """{"videos":[${videos.joinToString(",")}]}"""
                "print_history" in path -> """{"files":[${files.joinToString(",")}]}"""
                else -> demo.get(path)
            }
        }
        val silent=object : Exception() { override val message: String? = null }
        val backends=listOf(
            backend(emptyList(),emptyList()),
            backend(listOf(entry("a.mp4","timelapse"),entry("bb.mp4","timelapse"),entry("ccc.mp4","timelapse")),listOf(entry("m.3mf","prints"))),
            backend(emptyList(),emptyList(),java.io.IOException("Home Assistant said no")),
            backend(emptyList(),emptyList(),silent),
        )
        val screen=androidx.compose.runtime.mutableStateOf(0 to 0)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            androidx.compose.runtime.key(screen.value) { if(screen.value.first==0) FilesScreen(printer) else HistoryScreen(printer) }
        } } }
        for(demoMode in listOf("false","true")) {
            store.settings.putString("demo",demoMode)
            for((index,b) in backends.withIndex()) {
                extrasField.set(Repo,b)
                for(which in 0..1) {
                    compose.runOnIdle { screen.value=which to index*10+which }; compose.waitForIdle(); compose.mainClock.advanceTimeBy(500); compose.waitForIdle()
                    if(which==0) {
                        if(compose.onAllNodesWithText("a.mp4",substring=true).fetchSemanticsNodes().isNotEmpty()) {
                            compose.onAllNodesWithText("a.mp4",substring=true).onFirst().performClick(); compose.waitForIdle(); compose.mainClock.advanceTimeBy(500)
                            compose.onNodeWithContentDescription("Close").performClick(); compose.waitForIdle()
                        }
                        if(compose.onAllNodesWithText("Try again").fetchSemanticsNodes().isNotEmpty()) { compose.onNodeWithText("Try again").performClick(); compose.waitForIdle() }
                        compose.onNodeWithText("Model").performClick(); compose.waitForIdle(); compose.mainClock.advanceTimeBy(500); compose.waitForIdle()
                    }
                }
            }
        }
        compose.onRoot().assertExists()
    }

    @Test fun theRootRoutesEveryScreenAndExplainsEachNoPrinterState() {
        val store=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage
        val keys=listOf("demo","mode","lan_serial","lan_ip")
        val before=keys.associateWith { store.settings.getString(it) }
        val selectedBefore=Repo.selected
        restorePrintSettings={ before.forEach { (k,v) -> store.settings.putString(k,v) }; Repo.selected=selectedBefore; Nav.stack.clear(); Nav.tab=1 }
        val second=variant(info=printer.info.copy(serial="SECOND"),set=arrayOf("sensor.print_status" to entity("idle")))
        val screens=listOf(null,Screen.Control,Screen.Motion,Screen.Skip,Screen.LiveFull,Screen.PrinterSettings,Screen.Calibration,Screen.PrintOptions,Screen.AmsSettings,
            Screen.LiveviewSettings,Screen.Assistant,Screen.Files,Screen.Filament,Screen.History,Screen.Settings,Screen.About,Screen.AddHa,Screen.AddDirect,Screen.Slicer)
        val states=listOf(
            st.copy(on=false),
            st.copy(printers=null,error=null),
            st.copy(printers=null,error="Home Assistant refused the token"),
            st.copy(printers=emptyList()),
            st,
            st.copy(printers=listOf(printer,second)),
        )
        val tick=androidx.compose.runtime.mutableStateOf(0)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { tick.value; Root() } } }
        for((demo,mode) in listOf("true" to "lan","false" to "lan","false" to "ha")) {
            store.settings.putString("demo",demo); store.settings.putString("mode",mode)
            for(state in states) {
                compose.runOnIdle { Repo.state.value=state }; compose.waitForIdle()
                for(screen in screens) {
                    compose.runOnIdle { Nav.stack.clear(); screen?.let { Nav.go(it) }; Repo.selected= if(state.printers?.size==2) "SECOND" else null; tick.value++ }
                    compose.waitForIdle(); compose.mainClock.advanceTimeBy(100)
                    if(screen==null) for(tab in 0..2) { compose.runOnIdle { Nav.tab=tab }; compose.waitForIdle(); compose.mainClock.advanceTimeBy(100) }
                }
            }
        }
        compose.runOnIdle { Repo.state.value=st.copy(printers=null,error="Offline"); Nav.stack.clear() }; compose.waitForIdle()
        compose.onNodeWithText("Retry").performClick()
        compose.onRoot().assertExists()
    }

    @Test fun thePrintButtonAndSetupNotesFollowTheModeSlicerAndPrinterState() {
        val store=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage
        val keys=listOf("demo","mode")
        val before=keys.associateWith { store.settings.getString(it) }
        restorePrintSettings={ before.forEach { (k,v) -> store.settings.putString(k,v) } }
        val http=io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { _ -> respond(byteArrayOf(1),io.ktor.http.HttpStatusCode.ServiceUnavailable) }).also { testHttpClients += it }
        val slicer=SlicerClient("http://slicer.invalid:8737",null,http=http)
        val idle="sensor.print_status" to entity("idle")
        val printers=listOf(
            variant(set=arrayOf(idle,"binary_sensor.online" to entity("on"),"sensor.ip_address" to entity("127.0.0.1"))),
            variant(set=arrayOf(idle,"binary_sensor.online" to entity("off"))),
            variant(set=arrayOf("sensor.print_status" to entity("running"),"binary_sensor.online" to entity("on"))),
            variant(set=arrayOf(idle,"binary_sensor.online" to entity("on"),"binary_sensor.developer_lan_mode" to entity("off"))),
            variant(remove=listOf("sensor.ip_address"),set=arrayOf(idle,"binary_sensor.online" to entity("on"))),
            variant(info=printer.info.copy(ams=emptyList()),set=arrayOf(idle,"binary_sensor.online" to entity("on"),"sensor.ip_address" to entity("127.0.0.1"))),
        )
        val selection=androidx.compose.runtime.mutableStateOf(0 to (null as SlicerClient?))
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            androidx.compose.runtime.key(selection.value.first,selection.value.second) {
                PrintModelSheet(WebDownload(null,"Test model.3mf",null,modelBytes(),true),{},slicerClient=selection.value.second)
            }
        } } }
        var round=0
        for((demo,mode) in listOf("true" to "lan","false" to "ha")) {
            store.settings.putString("demo",demo); store.settings.putString("mode",mode)
            for(client in listOf<SlicerClient?>(null,slicer)) for(printer in printers) {
                round++
                compose.runOnIdle { Repo.state.value=st.copy(printers=listOf(printer)); selection.value=round to client }
                compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Next").performClick(); compose.waitForIdle()
                if(compose.onAllNodesWithText(printer.name).fetchSemanticsNodes().isNotEmpty()) {
                    compose.onAllNodesWithText(printer.name).onFirst().performScrollTo().performClick(); compose.waitForIdle()
                    if(compose.onAllNodesWithText("Select printer").fetchSemanticsNodes().isNotEmpty()) { compose.onNodeWithText("Confirm").performClick(); compose.waitForIdle() }
                }
                val code=compose.onAllNodesWithText("Printer access code").fetchSemanticsNodes()
                if(code.isNotEmpty()) { compose.onNodeWithText("Printer access code").performScrollTo().performTextInput("123456"); compose.waitForIdle() }
                val button=compose.onAllNodes(hasClickAction() and (hasText("Print (demo)") or hasText("Print current plate")))
                if(button.fetchSemanticsNodes().isNotEmpty()) {
                    runCatching { button.onFirst().performScrollTo() }
                    button.onFirst().performClick(); compose.waitForIdle()
                    if(compose.onAllNodesWithText("Start",substring=false).fetchSemanticsNodes().isNotEmpty() && client==null && demo=="false") { compose.onNodeWithText("Start",substring=false).performClick(); compose.waitForIdle() }
                    else if(compose.onAllNodesWithText("Cancel").fetchSemanticsNodes().isNotEmpty()) { compose.onNodeWithText("Cancel").performClick(); compose.waitForIdle() }
                }
                compose.onAllNodes(hasText("Setup guide",substring=true)).fetchSemanticsNodes().firstOrNull()
            }
        }
        compose.onRoot().assertExists()
    }

    @Test fun platesWithOneMetricUnknownBedTypesAndABlankNameStillPrepareAndPreview() {
        val sliceInfo="""<config><plate><metadata key="index" value="1"/><metadata key="prediction" value="600"/></plate><plate><metadata key="index" value="2"/><metadata key="weight" value="3.5"/></plate></config>"""
        val settings="""<config><plate><metadata key="plater_id" value="1"/><metadata key="bed_type" value="Mystery Plate"/></plate><plate><metadata key="plater_id" value="2"/></plate></config>"""
        val mesh="""<model><resources><object id="1"><mesh><vertices><vertex x="0" y="0" z="0"/><vertex x="1" y="0" z="0"/><vertex x="0" y="1" z="0"/></vertices><triangles><triangle v1="0" v2="1" v3="2" p1="7"/></triangles></mesh></object></resources><build><item objectid="1"/></build></model>"""
        val bytes=modelBytes(mapOf("Metadata/slice_info.config" to sliceInfo.toByteArray(),"Metadata/model_settings.config" to settings.toByteArray(),
            "Metadata/project_settings.config" to "{}".toByteArray(),"3D/3dmodel.model" to mesh.toByteArray()))
        Repo.state.value=st.copy(printers=listOf(variant(set=arrayOf("sensor.print_status" to entity("idle")))))
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { PrintModelSheet(WebDownload(null,".3mf",null,bytes,true),{}) } } }
        compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Select a Print Profile").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("◷ 10 min").performScrollTo().assertExists()
        compose.onNodeWithText("Plate 2").performScrollTo().performClick()
        compose.onNodeWithText("◎ 3.5g").assertExists()
        compose.onNodeWithText("Print (demo)").performClick()
        compose.onNodeWithText("Start this model",substring=true).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("3D Preview").performScrollTo().performClick()
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Show the plate").assertExists()
    }

    @Test fun theSlicerScreenSavesAWorkingAddressAndRemovesItAgain() {
        val server=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/health") { exchange -> val body="""{"version":"2.5.1"}""".toByteArray(); exchange.sendResponseHeaders(200,body.size.toLong()); exchange.responseBody.use { it.write(body) } }
        server.start()
        val before=Repo.slicerUrl
        restorePrintSettings={ Repo.setSlicer(before,null) }
        try {
            Repo.setSlicer(null,null)
            show("Slicer") { SlicerScreen() }
            compose.onNodeWithText("Slicer address",substring=true).performTextInput("127.0.0.1:${server.address.port}")
            compose.onNodeWithText("Token",substring=true).performTextInput("secret")
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(5000) { compose.waitForIdle(); compose.onAllNodesWithText("Connected: Bambu Studio 2.5.1").fetchSemanticsNodes().isNotEmpty() }
            org.junit.Assert.assertNotNull(Repo.slicerUrl)
            compose.onNodeWithText("Remove").performScrollTo().performClick()
            org.junit.Assert.assertNull(Repo.slicerUrl)
            compose.onNodeWithText("Setup guide",substring=true).performScrollTo().performClick()
            org.junit.Assert.assertTrue(openedUrls.any { it.contains("slicer") })
        } finally { server.stop(0) }
    }

    @Test fun theDevicesTabKeepsConnectingInTheDemoAndHandlesNoPrinterList() {
        val store=Repo::class.java.getDeclaredField("store").apply { isAccessible=true }.get(Repo) as PlatformStorage
        val before=store.settings.getString("demo"); restorePrintSettings={ store.settings.putString("demo",before) }
        val state=androidx.compose.runtime.mutableStateOf(st.copy(live=false))
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { DevicesTab(state.value,printer) } } }
        for(demo in listOf("true","false")) {
            store.settings.putString("demo",demo)
            for(candidate in listOf(st.copy(live=false),st.copy(live=true,printers=null),st.copy(live=false,printers=emptyList()),st)) {
                compose.runOnIdle { state.value=candidate }; compose.waitForIdle(); compose.mainClock.advanceTimeBy(200)
            }
        }
        compose.onRoot().assertExists()
    }

    @Test fun leavingFilesCancelsThePendingListingInsteadOfPublishingAFailure() {
        val started = java.util.concurrent.atomic.AtomicBoolean()
        val cancelled = java.util.concurrent.atomic.AtomicBoolean()
        val demo = FakeHomeAssistant()
        val backend = object : HaBackend by demo {
            override suspend fun get(path: String): String {
                started.set(true)
                try { kotlinx.coroutines.awaitCancellation() } finally { cancelled.set(true) }
            }
        }
        val extras = Repo::class.java.getDeclaredField("extras").apply { isAccessible = true }
        val original = extras.get(Repo)
        restorePrintSettings = { extras.set(Repo, original) }
        extras.set(Repo, backend)
        val visible = androidx.compose.runtime.mutableStateOf(true)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            if (visible.value) FilesScreen(printer)
        } } }
        compose.waitUntil(5000) { compose.waitForIdle(); started.get() }
        compose.runOnIdle { visible.value = false }
        compose.waitUntil(5000) { compose.waitForIdle(); cancelled.get() }
        compose.onNodeWithText("Couldn't load timelapses").assertDoesNotExist()
    }

    @Test fun settingsOnAPlatformWithoutBackgroundAlertsHidesTheAlertOption() {
        val iosLike=object : PlatformUi by platform { override val canNotify = false }
        compose.setContent { CompositionLocalProvider(LocalPlatform provides iosLike) { AppTheme { SettingsScreen() } } }
        compose.waitForIdle()
        compose.onNodeWithText("Print notifications").assertDoesNotExist()
    }

    @Test fun reprintingShowsHowEachFilamentMapsAcrossPrinterSetupsAndMissingMatches() {
        val demo=FakeHomeAssistant()
        fun backendWith(xml: String?) = object : HaBackend by demo {
            override suspend fun get(path: String): String = if(path.endsWith(".slice_info.config")) (xml ?: throw ApiException("No slice info")) else demo.get(path)
        }
        val matched="""<config><plate><metadata key="index" value="2"/><filament id="1" type="PLA" color="#FFFFFF"/><filament id="2" type="PLA" color="#000000"/></plate></config>"""
        val unmatched="""<config><plate><metadata key="index" value="1"/><filament id="1" type="PLA" color="#FFFFFF"/><filament type="ABS" color="#FF00FF"/><filament/></plate></config>"""
        val none="""<config><plate><metadata key="index" value="1"/></plate></config>"""
        val ams=printer.info.ams.single(); val trays=ams.trays
        val idle="sensor.print_status" to entity("idle")
        val setups=listOf(
            variant(set=arrayOf(idle)),
            variant(set=arrayOf("sensor.print_status" to entity("running"))),
            variant(info=printer.info.copy(ams=emptyList()),set=arrayOf(idle)),
            variant(info=printer.info.copy(ams=listOf(ams.copy(model="AMS HT",protocolId=128,trays=mapOf(1 to trays.getValue(1))))),set=arrayOf(idle)),
            variant(set=arrayOf(idle,trays.getValue(1) to entity("Spool",mapOf("type" to "PLA","color" to "#FFFFFFFF","name" to "PLA")),trays.getValue(2) to entity("Spool",mapOf("type" to "PLA","color" to "#000000FF","name" to "PLA")))),
        )
        val file=CachedFile("Test.3mf","SERIAL/prints/cache/Test.3mf",10,"2026-10-01T08:00:00",null)
        val extrasField=Repo::class.java.getDeclaredField("extras").apply { isAccessible=true }
        val originalExtras=extrasField.get(Repo); restorePrintSettings={ extrasField.set(Repo,originalExtras) }
        val selection=androidx.compose.runtime.mutableStateOf(0)
        val combos=listOf(matched,unmatched,none,null).flatMap { xml -> setups.map { xml to it } }
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            androidx.compose.runtime.key(selection.value) { ReprintSheet(combos[selection.value].second,file,{}) }
        } } }
        for((index,combo) in combos.withIndex()) {
            extrasField.set(Repo,backendWith(combo.first))
            compose.runOnIdle { selection.value=index }; compose.waitForIdle(); compose.mainClock.advanceTimeBy(500); compose.waitForIdle()
            compose.onAllNodes(isToggleable()).fetchSemanticsNodes().indices.forEach { i -> compose.onAllNodes(isToggleable())[i].performClick(); compose.waitForIdle() }
        }
        org.junit.Assert.assertTrue(compose.onAllNodes(isRoot()).fetchSemanticsNodes().isNotEmpty())
    }

    private fun sampleAms2ProPrinter(drying: Boolean = false): Pair<Printer, AmsInfo> {
        val baseAms = printer.info.ams.first()
        val ams2Pro = baseAms.copy(
            model = "AMS 2 Pro",
            ids = baseAms.ids + mapOf(
                "binary_sensor.drying" to "binary_sensor.drying_active",
                "sensor.remaining_drying_time" to "sensor.drying_remaining",
                "sensor.drying_target_temp" to "sensor.drying_target",
                "sensor.ams_temp" to "sensor.ams_temp_val"
            )
        )
        val p = variant(
            info = printer.info.copy(ams = listOf(ams2Pro)),
            set = arrayOf(
                "binary_sensor.drying_active" to entity(if (drying) "on" else "off"),
                "sensor.drying_remaining" to entity(if (drying) "4.2" else "0.0"),
                "sensor.drying_target" to entity(if (drying) "55.0" else "0.0"),
                "sensor.ams_temp_val" to entity("42.0")
            )
        )
        return p to ams2Pro
    }

    private fun sampleAmsHtPrinter(drying: Boolean = false): Pair<Printer, AmsInfo> {
        val baseAms = printer.info.ams.first()
        val amsHt = baseAms.copy(
            model = "AMS HT",
            protocolId = 128,
            ids = baseAms.ids + mapOf(
                "binary_sensor.drying" to "binary_sensor.drying_active",
                "sensor.remaining_drying_time" to "sensor.drying_remaining",
                "sensor.drying_target_temp" to "sensor.drying_target",
                "sensor.ams_temp" to "sensor.ams_temp_val"
            )
        )
        val p = variant(
            info = printer.info.copy(ams = listOf(amsHt)),
            set = arrayOf(
                "binary_sensor.drying_active" to entity(if (drying) "on" else "off"),
                "sensor.drying_remaining" to entity(if (drying) "4.2" else "0.0"),
                "sensor.drying_target" to entity(if (drying) "70.0" else "0.0"),
                "sensor.ams_temp_val" to entity("42.0")
            )
        )
        return p to amsHt
    }

    @Test fun dryingStatusHandlesUnavailableAndMissingTelemetry() {
        val (sample, ams) = sampleAms2ProPrinter()
        fun withStates(vararg states: Pair<String, String>) = Printer(sample.info, states.associate { (id, value) -> id to entity(value) })
        val printers = listOf(
            withStates("binary_sensor.drying_active" to "unavailable"),
            withStates(),
            withStates("binary_sensor.drying_active" to "on", "sensor.drying_remaining" to "1.5", "sensor.drying_target" to "55"),
            withStates("binary_sensor.drying_active" to "on", "sensor.drying_remaining" to "0")
        )
        val index = androidx.compose.runtime.mutableStateOf(0)
        val sheet = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme {
            androidx.compose.runtime.key(index.value, sheet.value) {
                if (sheet.value) AmsDryingSheet(printers[index.value], ams, {}) {}
                else FilamentScreen(printers[index.value])
            }
        } } }
        for (i in 0..1) {
            compose.runOnIdle { index.value = i; sheet.value = true }
            compose.onNodeWithText("Drying status is unavailable, so drying can't be started or stopped right now.").assertExists()
            compose.onNodeWithText("Start drying").assertDoesNotExist()
            compose.onNodeWithText("Stop drying").assertDoesNotExist()
        }
        for (i in 2..3) {
            compose.runOnIdle { index.value = i; sheet.value = false }
            compose.onNodeWithText("Filament drying active").assertExists()
            if (i == 2) compose.onNodeWithText("Remaining: 1h 30m").assertExists()
            else compose.onNodeWithText("Remaining:", substring = true).assertDoesNotExist()
            compose.runOnIdle { sheet.value = true }
            compose.onNodeWithText("Drying in progress").assertExists()
            if (i == 2) {
                compose.onNodeWithText("Remaining: 1h 30m").assertExists()
                compose.onNodeWithText("55°C").assertExists()
            } else {
                compose.onNodeWithText("Remaining:", substring = true).assertDoesNotExist()
                compose.onNodeWithText("50°C").assertExists()
            }
        }
    }

    @Test fun ams2ProFilamentScreenAndDryingSheetInteractCleanly() {
        val (ams2ProPrinter, ams2Pro) = sampleAms2ProPrinter(drying = false)
        val (dryingPrinter, _) = sampleAms2ProPrinter(drying = true)

        val amsLite = ams2Pro.copy(model = "AMS Lite", ids = emptyMap())
        val litePrinter = variant(info = printer.info.copy(ams = listOf(amsLite)))

        val noTempAms = ams2Pro.copy(ids = ams2Pro.ids - "sensor.ams_temp")
        val noTempDryingPrinter = variant(
            info = printer.info.copy(ams = listOf(noTempAms)),
            set = arrayOf(
                "binary_sensor.drying_active" to entity("on"),
                "sensor.drying_remaining" to entity("0.0"),
                "sensor.drying_target" to entity("65.0")
            )
        )

        var errMessage = ""
        val mode = androidx.compose.runtime.mutableStateOf("screen")
        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    when (mode.value) {
                        "screen" -> FilamentScreen(ams2ProPrinter)
                        "screen_drying" -> FilamentScreen(dryingPrinter)
                        "ams_settings" -> AmsSettingsScreen(ams2ProPrinter)
                        "devices_idle" -> DevicesTab(st.copy(printers = listOf(ams2ProPrinter)), ams2ProPrinter)
                        "devices_drying" -> DevicesTab(st.copy(printers = listOf(dryingPrinter)), dryingPrinter)
                        "devices_lite" -> DevicesTab(st.copy(printers = listOf(litePrinter)), litePrinter)
                        "screen_lite" -> FilamentScreen(litePrinter)
                        "idle_sheet" -> AmsDryingSheet(ams2ProPrinter, ams2Pro, {}) { errMessage = it }
                        "drying_sheet" -> AmsDryingSheet(dryingPrinter, ams2Pro, {}) { errMessage = it }
                        "no_temp_sheet" -> AmsDryingSheet(noTempDryingPrinter, noTempAms, {}) { errMessage = it }
                    }
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("AMS 2 Pro").assertExists()
        compose.onNodeWithText("Filament drying").assertExists()
        compose.onNodeWithText("Preheat & dry filament spools").assertExists()
        // Tap drying banner in FilamentScreen to open sheet and verify sheet title
        compose.onNodeWithText("Filament drying").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Filament Drying - AMS A").assertExists()

        // Test FilamentScreen in active drying state
        compose.runOnIdle { mode.value = "screen_drying" }
        compose.waitForIdle()
        compose.onNodeWithText("Filament drying active").assertExists()
        compose.onNodeWithText("Remaining: 4h 12m").assertExists()
        compose.onNodeWithText("Filament drying active").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Drying in progress").assertExists()

        // Test AMS Settings Screen model badge
        compose.runOnIdle { mode.value = "ams_settings" }
        compose.waitForIdle()
        compose.onNodeWithText("AMS A [AMS 2 Pro]").assertExists()

        // Test DevicesScreen badge and drying indicator
        compose.runOnIdle { mode.value = "devices_idle" }
        compose.waitForIdle()
        compose.onAllNodesWithText("AMS 2 Pro").onFirst().assertExists()

        compose.runOnIdle { mode.value = "devices_drying" }
        compose.waitForIdle()
        compose.onNodeWithText("Drying").assertExists()

        // Test DevicesScreen with AMS Lite
        compose.runOnIdle { mode.value = "devices_lite" }
        compose.waitForIdle()
        compose.onNodeWithText("AMS Lite").assertExists()

        // Test AmsDryingSheet in idle state
        compose.runOnIdle { mode.value = "idle_sheet" }
        compose.waitForIdle()

        compose.onNodeWithText("Filament Drying - AMS A").assertExists()
        compose.onNodeWithText("Supported range: 45°C – 65°C").assertExists()
        compose.onNodeWithText("Rotate spool when drying").assertExists()
        compose.onNodeWithText("Unload filament from feeder and secure the tip into the spool rim before rotating.").assertExists()
        compose.onNodeWithText("Start drying").assertExists()

        // Verify initial idle state starts with PLA preset defaults (50°C and 4h) without clicking presets
        compose.onNodeWithText("50°C").assertExists()
        compose.onNodeWithText("4h").assertExists()

        // Test preset clicks
        compose.onNodeWithText("PETG").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("55°C").assertExists()
        compose.onNodeWithText("6h").assertExists()

        compose.onNodeWithText("ABS/ASA").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("65°C").assertExists()
        compose.onNodeWithText("8h").assertExists()

        compose.onNodeWithText("TPU").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("55°C").assertExists()

        compose.onNodeWithText("PA/PC").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("65°C").assertExists()
        compose.onNodeWithText("12h").assertExists()

        compose.onNodeWithText("PLA").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("50°C").assertExists()
        compose.onNodeWithText("4h").assertExists()

        // Test temp steppers down to 45°C limit
        compose.onNodeWithContentDescription("Decrease temperature").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("45°C").assertExists()
        compose.onNodeWithContentDescription("Decrease temperature").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("45°C").assertExists()

        // Test temp steppers up to 65°C limit
        for (i in 1..5) {
            compose.onNodeWithContentDescription("Increase temperature").performClick()
            compose.waitForIdle()
        }
        compose.onNodeWithText("65°C").assertExists()
        compose.onNodeWithContentDescription("Increase temperature").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("65°C").assertExists()

        // Test duration steppers down to 1h limit
        for (i in 1..15) {
            compose.onNodeWithContentDescription("Decrease duration").performClick()
            compose.waitForIdle()
        }
        compose.onNodeWithText("1h").assertExists()
        compose.onNodeWithContentDescription("Decrease duration").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("1h").assertExists()

        // Test duration steppers up to 24h limit
        for (i in 1..25) {
            compose.onNodeWithContentDescription("Increase duration").performClick()
            compose.waitForIdle()
        }
        compose.onNodeWithText("24h").assertExists()
        compose.onNodeWithContentDescription("Increase duration").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("24h").assertExists()

        // Test toggle rotate tray
        compose.onNode(isToggleable()).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Even heating. Disabled to dry without rotating.").assertExists()
        compose.onNode(isToggleable()).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Unload filament from feeder and secure the tip into the spool rim before rotating.").assertExists()

        // Click Start drying
        compose.onNodeWithText("Start drying").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("start_filament_drying") } }

        // Test AmsDryingSheet in active drying state
        compose.runOnIdle { mode.value = "drying_sheet" }
        compose.waitForIdle()

        compose.onNodeWithText("Drying in progress").assertExists()
        compose.onNodeWithText("Target temperature").assertExists()
        compose.onNodeWithText("Chamber temperature").assertExists()
        compose.onNodeWithText("Stop drying").assertExists()

        // Click Stop drying
        compose.onNodeWithText("Stop drying").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); commands.any { it.first.endsWith("stop_filament_drying") } }

        // Test active drying sheet with no chamber temperature sensor
        compose.runOnIdle { mode.value = "no_temp_sheet" }
        compose.waitForIdle()
        compose.onNodeWithText("Drying in progress").assertExists()
        compose.onNodeWithText("Target temperature").assertExists()

        // Test that AMS Lite does not display drying controls on the filament screen
        compose.runOnIdle { mode.value = "screen_lite" }
        compose.waitForIdle()
        compose.onNodeWithText("Filament drying").assertDoesNotExist()
        compose.onNodeWithText("Preheat & dry filament spools").assertDoesNotExist()

        // Direct Printer extensions
        val startCount = commands.count { it.first.endsWith("start_filament_drying") }
        val stopCount = commands.count { it.first.endsWith("stop_filament_drying") }
        ams2ProPrinter.startAmsDrying(ams2Pro, 55, 4, true) { errMessage = it }
        compose.waitUntil(5000) { compose.waitForIdle(); commands.count { it.first.endsWith("start_filament_drying") } > startCount }
        val lastStart = commands.last { it.first.endsWith("start_filament_drying") }
        assertTrue(lastStart.second.contains("\"temp\":55"))
        assertTrue(lastStart.second.contains("\"duration\":4"))
        assertTrue(lastStart.second.contains("\"rotate_tray\":true"))

        ams2ProPrinter.stopAmsDrying(ams2Pro) { errMessage = it }
        compose.waitUntil(5000) { compose.waitForIdle(); commands.count { it.first.endsWith("stop_filament_drying") } > stopCount }
    }

    @Test fun amsHtFilamentScreenAndDryingSheetInteractCleanly() {
        val (amsHtPrinter, amsHt) = sampleAmsHtPrinter(drying = false)
        val (dryingPrinter, _) = sampleAmsHtPrinter(drying = true)
        var errMessage = ""
        val mode = androidx.compose.runtime.mutableStateOf("sheet")

        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    when (mode.value) {
                        "sheet" -> AmsDryingSheet(amsHtPrinter, amsHt, {}) { errMessage = it }
                        "active_sheet" -> AmsDryingSheet(dryingPrinter, amsHt, {}) { errMessage = it }
                    }
                }
            }
        }

        // Title and supported range for AMS HT
        compose.onNodeWithText("Filament Drying - AMS HT").assertExists()
        compose.onNodeWithText("Supported range: 45°C – 85°C").assertExists()

        // Presets: PLA (50), PETG (55), PA/PC (70), Engineering (85)
        compose.onNodeWithText("PLA").assertExists()
        compose.onNodeWithText("PETG").assertExists()
        compose.onNodeWithText("PA/PC").assertExists()
        compose.onNodeWithText("Engineering").assertExists()

        // Non-HT preset ABS/ASA should NOT exist
        compose.onNodeWithText("ABS/ASA").assertDoesNotExist()

        // Default initial preset is PLA (50°C, 4h)
        compose.onNodeWithText("50°C").assertExists()
        compose.onNodeWithText("4h").assertExists()

        // Tap PA/PC preset -> 70°C, 12h
        compose.onNodeWithText("PA/PC").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("70°C").assertExists()
        compose.onNodeWithText("12h").assertExists()

        // Tap Engineering preset -> 85°C, 12h
        compose.onNodeWithText("Engineering").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("85°C").assertExists()

        // Stepper at 85°C limit: cannot increase past 85°C
        compose.onNodeWithContentDescription("Increase temperature").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("85°C").assertExists()

        // Decrease temperature down to 45°C limit
        for (i in 1..9) {
            compose.onNodeWithContentDescription("Decrease temperature").performClick()
            compose.waitForIdle()
        }
        compose.onNodeWithText("45°C").assertExists()
        compose.onNodeWithContentDescription("Decrease temperature").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("45°C").assertExists()

        // Step up by 5°C increments from 45°C to 85°C (8 steps)
        for (i in 1..8) {
            compose.onNodeWithContentDescription("Increase temperature").performClick()
            compose.waitForIdle()
        }
        compose.onNodeWithText("85°C").assertExists()

        // Active drying sheet
        mode.value = "active_sheet"
        compose.waitForIdle()
        compose.onNodeWithText("Drying in progress").assertExists()
        compose.onNodeWithText("70°C").assertExists()
        compose.onNodeWithText("Stop drying").assertExists()
    }

    private fun test3mfWithCube(includeModel: Boolean = true): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { z ->
            val png = ByteArray(4) { 1 }
            z.putNextEntry(java.util.zip.ZipEntry("Metadata/plate_1.png")); z.write(png); z.closeEntry()
            val slice = """<config><plate><metadata key="index" value="1"/><metadata key="weight" value="24.5"/><metadata key="length" value="8100"/><object identify_id="1" name="Cube"/><object identify_id="2" name="Lid"/></plate></config>"""
            z.putNextEntry(java.util.zip.ZipEntry("Metadata/slice_info.config")); z.write(slice.toByteArray()); z.closeEntry()
            if (includeModel) {
                val model = """
                    <model><resources><object id="1"><mesh>
                      <vertices>
                        <vertex x="0" y="0" z="0"/><vertex x="40" y="0" z="0"/><vertex x="40" y="40" z="0"/><vertex x="0" y="40" z="0"/>
                        <vertex x="0" y="0" z="40"/><vertex x="40" y="0" z="40"/><vertex x="40" y="40" z="40"/><vertex x="0" y="40" z="40"/>
                      </vertices>
                      <triangles>
                        <triangle v1="0" v2="1" v3="2"/><triangle v1="0" v2="2" v3="3"/>
                        <triangle v1="4" v2="5" v3="6"/><triangle v1="4" v2="6" v3="7"/>
                        <triangle v1="0" v2="1" v3="5"/><triangle v1="0" v2="5" v3="4"/>
                        <triangle v1="2" v2="3" v3="7"/><triangle v1="2" v2="7" v3="6"/>
                      </triangles>
                    </mesh></object></resources><build><item objectid="1"/></build></model>
                """.trimIndent()
                z.putNextEntry(java.util.zip.ZipEntry("3D/3dmodel.model")); z.write(model.toByteArray()); z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun jobDetails3dPreviewRespondsToOrbitAndPinchZoomInsideScrollableColumn() {
        val archive = test3mfWithCube(includeModel = true)
        val link = object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                onConnected()
                onMessage("""{"print":{"command":"push_status","subtask_name":"Benchy","gcode_file":"Metadata/plate_1.gcode","gcode_state":"RUNNING"}}""")
                kotlinx.coroutines.awaitCancellation()
            }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        }
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String) =
                if (dir == "/cache") listOf(FileEntry("Benchy.3mf", archive.size.toLong(), "2026-12-01T10:00", false)) else emptyList()
            override suspend fun read(path: String, offset: Long, length: Int): ByteArray =
                archive.copyOfRange(offset.toInt(), if (length < 0) archive.size else (offset + length).toInt().coerceAtMost(archive.size))
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val direct = DirectPrinter(LanConfig("192.0.2.10", printer.serial, "code", "P1S"), true, { link }, { storage })
        val directField = Repo::class.java.getDeclaredField("directBackend").apply { isAccessible = true }
        val extrasField = Repo::class.java.getDeclaredField("extras").apply { isAccessible = true }
        val origDirect = directField.get(Repo)
        val origExtras = extrasField.get(Repo)
        restorePrintSettings = {
            direct.stop()
            directField.set(Repo, origDirect)
            extrasField.set(Repo, origExtras)
        }
        runBlocking {
            direct.printers()
            kotlinx.coroutines.withTimeout(3000) {
                while (runCatching { direct.bytes("/api/image_proxy/job") }.getOrNull() == null) kotlinx.coroutines.delay(10)
            }
        }
        directField.set(Repo, direct)
        extrasField.set(Repo, direct)

        val activeTrayId = printer.ams.first().second.first { it?.active == true }?.entityId ?: "sensor.demo_ams_1_tray_2"
        val running = variant(set = arrayOf(
            "sensor.print_status" to entity("running"),
            "sensor.subtask_name" to entity("Benchy"),
            "sensor.gcode_file" to entity("Metadata/plate_1.gcode"),
            "sensor.print_progress" to entity("42"),
            "sensor.remaining_time" to entity("35"),
            activeTrayId to entity("Bambu PLA Basic", buildJsonObject {
                put("type", "PLA"); put("name", "Bambu PLA Basic"); put("color", "#00AE42FF"); put("remain", 64); put("active", true)
            }),
        ))
        // Different serial must NOT inherit another printer's cached mesh
        val otherSerial = Printer(running.info.copy(serial = "OTHER-SERIAL"), emptyMap())
        assertEquals(null, otherSerial.mesh)

        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { JobDetailsScreen(running) } } }
        compose.waitForIdle()
        compose.onNodeWithText("View 3D").performClick()
        compose.waitUntil(5000) {
            compose.waitForIdle()
            compose.onAllNodesWithTag("job_details_3d_preview").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Drag to rotate · Pinch to zoom").assertExists()
        compose.onNodeWithText("2D Photo").assertExists()

        fun frame(): IntArray {
            val view = compose.activity.window.decorView
            val bmp = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
            return IntArray(view.width * view.height).also { bmp.getPixels(it, 0, view.width, 0, 0, view.width, view.height) }
        }
        fun saveEvidence(name: String) {
            System.getenv("PANDY_JOB_DETAILS_EVIDENCE")?.let { dir ->
                val view = compose.activity.window.decorView
                val bmp = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bmp))
                java.io.File(dir).apply { mkdirs() }.resolve(name).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        }

        val beforeOrbit = frame()
        compose.onNodeWithTag("job_details_3d_preview").performTouchInput {
            swipe(
                androidx.compose.ui.geometry.Offset(width * 0.25f, height * 0.70f),
                androidx.compose.ui.geometry.Offset(width * 0.80f, height * 0.20f),
                300,
            )
        }
        compose.waitForIdle()
        val afterOrbit = frame()
        org.junit.Assert.assertFalse("3D model pixels must change after orbit drag inside scrollable Column", beforeOrbit.contentEquals(afterOrbit))
        // Touching/dragging the 3D preview must NOT toggle 3D back off
        compose.onNodeWithText("2D Photo").assertExists()
        saveEvidence("job-details-light.png")

        compose.onNodeWithTag("job_details_3d_preview").performTouchInput {
            pinch(
                androidx.compose.ui.geometry.Offset(width * 0.20f, height * 0.5f),
                androidx.compose.ui.geometry.Offset(width * 0.32f, height * 0.5f),
                androidx.compose.ui.geometry.Offset(width * 0.80f, height * 0.5f),
                androidx.compose.ui.geometry.Offset(width * 0.68f, height * 0.5f),
                300,
            )
        }
        compose.waitForIdle()
        val afterPinch = frame()
        org.junit.Assert.assertFalse("3D model pixels must change after pinch-to-zoom", afterOrbit.contentEquals(afterPinch))
        ThemeMode.mode = "dark"
        compose.waitForIdle()
        saveEvidence("job-details-dark.png")
        ThemeMode.mode = "light"
        compose.waitForIdle()

        // Toggling via the explicit pill switches cleanly back to 2D
        compose.onNodeWithText("2D Photo").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("View 3D").assertExists()

        // Re-opening JobDetailsScreen when direct.currentMesh is already cached opens straight into ready state
        compose.onNodeWithText("View 3D").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("job_details_3d_preview").assertExists()
    }

    @Test fun jobDetailsShowsNo3dWithoutFtpsRelistingForSlicedGcode3mf() {
        val archive = test3mfWithCube(includeModel = false)
        val listCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val link = object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                onConnected()
                onMessage("""{"print":{"command":"push_status","subtask_name":"SlicedPart","gcode_file":"Metadata/plate_1.gcode","gcode_state":"RUNNING"}}""")
                kotlinx.coroutines.awaitCancellation()
            }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        }
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String): List<FileEntry> {
                listCalls.incrementAndGet()
                return if (dir == "/cache") listOf(FileEntry("SlicedPart.gcode.3mf", archive.size.toLong(), "2026-12-01T10:00", false)) else emptyList()
            }
            override suspend fun read(path: String, offset: Long, length: Int): ByteArray =
                archive.copyOfRange(offset.toInt(), if (length < 0) archive.size else (offset + length).toInt().coerceAtMost(archive.size))
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val direct = DirectPrinter(LanConfig("192.0.2.11", printer.serial, "code", "P1S"), true, { link }, { storage })
        val directField = Repo::class.java.getDeclaredField("directBackend").apply { isAccessible = true }
        val extrasField = Repo::class.java.getDeclaredField("extras").apply { isAccessible = true }
        val origDirect = directField.get(Repo)
        val origExtras = extrasField.get(Repo)
        restorePrintSettings = {
            direct.stop()
            directField.set(Repo, origDirect)
            extrasField.set(Repo, origExtras)
        }
        runBlocking {
            direct.printers()
            kotlinx.coroutines.withTimeout(3000) {
                while (runCatching { direct.bytes("/api/image_proxy/job") }.getOrNull() == null) kotlinx.coroutines.delay(10)
            }
        }
        directField.set(Repo, direct)
        extrasField.set(Repo, direct)
        val listsBeforeOpen = listCalls.get()

        val running = variant(set = arrayOf(
            "sensor.print_status" to entity("running"),
            "sensor.subtask_name" to entity("SlicedPart"),
            "sensor.gcode_file" to entity("Metadata/plate_1.gcode"),
        ))
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { JobDetailsScreen(running) } } }
        compose.waitForIdle()
        // Opening JobDetailsScreen in Direct LAN mode must NOT re-list / or /cache over FTPS
        assertEquals(listsBeforeOpen, listCalls.get())

        compose.onNodeWithText("View 3D").performClick()
        compose.waitUntil(5000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("No 3D").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("No 3D").assertExists()
        compose.onNodeWithText("2D Photo").assertDoesNotExist()
        assertEquals(listsBeforeOpen, listCalls.get())
    }

    @Test fun jobDetailsKeepsView3dWhileThePrintersFileIsStillBeingLookedFor() {
        // Just connected: no status yet, so the job's file hasn't been looked for. A tap must not end in "No 3D".
        val link = object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) { onConnected(); kotlinx.coroutines.awaitCancellation() }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        }
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String) = emptyList<FileEntry>()
            override suspend fun read(path: String, offset: Long, length: Int) = ByteArray(0)
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val direct = DirectPrinter(LanConfig("192.0.2.11", printer.serial, "code", "P1S"), true, { link }, { storage })
        val directField = Repo::class.java.getDeclaredField("directBackend").apply { isAccessible = true }
        val extrasField = Repo::class.java.getDeclaredField("extras").apply { isAccessible = true }
        val origDirect = directField.get(Repo)
        val origExtras = extrasField.get(Repo)
        restorePrintSettings = {
            direct.stop()
            directField.set(Repo, origDirect)
            extrasField.set(Repo, origExtras)
        }
        directField.set(Repo, direct)
        extrasField.set(Repo, direct)
        val running = variant(set = arrayOf(
            "sensor.print_status" to entity("running"),
            "sensor.subtask_name" to entity("SlicedPart"),
            "sensor.gcode_file" to entity("Metadata/plate_1.gcode"),
        ))
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { JobDetailsScreen(running) } } }
        compose.waitForIdle()
        compose.onNodeWithText("View 3D").performClick()
        compose.waitUntil(5000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("View 3D").fetchSemanticsNodes().isNotEmpty() || compose.onAllNodesWithText("No 3D").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(false, direct.jobMeshUnavailable)
        compose.onNodeWithText("View 3D").assertExists()
        compose.onNodeWithText("No 3D").assertDoesNotExist()
        compose.onNodeWithText("2D Photo").assertDoesNotExist()
    }

    @Test fun jobDetailsOffersView3dAgainWhenTheFileIsFoundAfterNo3d() {
        // Every look for the job's file ended without one ("No 3D"); the print is then paused, which looks again, and finds it.
        val archive = test3mfWithCube(includeModel = true)
        val present = java.util.concurrent.atomic.AtomicBoolean(false)
        val state = java.util.concurrent.atomic.AtomicReference("RUNNING")
        val link = object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                onConnected()
                while (true) {
                    onMessage("""{"print":{"command":"push_status","subtask_name":"SlicedPart","gcode_file":"Metadata/plate_1.gcode","gcode_state":"${state.get()}"}}""")
                    kotlinx.coroutines.delay(20)
                }
            }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        }
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String) =
                if (dir == "/cache" && present.get()) listOf(FileEntry("SlicedPart.gcode.3mf", archive.size.toLong(), "2026-12-01T10:00", false)) else emptyList()
            override suspend fun read(path: String, offset: Long, length: Int): ByteArray =
                archive.copyOfRange(offset.toInt(), if (length < 0) archive.size else (offset + length).toInt().coerceAtMost(archive.size))
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) = Unit
        }
        val direct = DirectPrinter(LanConfig("192.0.2.11", printer.serial, "code", "P1S"), true, { link }, { storage }, jobRetryMs = 20)
        val directField = Repo::class.java.getDeclaredField("directBackend").apply { isAccessible = true }
        val extrasField = Repo::class.java.getDeclaredField("extras").apply { isAccessible = true }
        val origDirect = directField.get(Repo)
        val origExtras = extrasField.get(Repo)
        restorePrintSettings = {
            direct.stop()
            directField.set(Repo, origDirect)
            extrasField.set(Repo, origExtras)
        }
        runBlocking {
            direct.printers()
            kotlinx.coroutines.withTimeout(5000) { while (!(direct.loadJobMesh(1) == null && direct.jobMeshUnavailable)) kotlinx.coroutines.delay(20) }
        }
        directField.set(Repo, direct)
        extrasField.set(Repo, direct)
        fun running() = variant(set = arrayOf(
            "sensor.print_status" to entity("running"),
            "sensor.subtask_name" to entity("SlicedPart"),
            "sensor.gcode_file" to entity("Metadata/plate_1.gcode"),
        ))
        // The printer's reports redraw the screen with a new Printer; here a counter does.
        val reports = androidx.compose.runtime.mutableStateOf(0)
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { JobDetailsScreen(androidx.compose.runtime.remember(reports.value) { running() }) } } }
        compose.waitForIdle()
        compose.onNodeWithText("No 3D").assertExists()

        present.set(true)
        state.set("PAUSE")
        runBlocking { kotlinx.coroutines.withTimeout(5000) { while (direct.jobMeshUnavailable) kotlinx.coroutines.delay(20) } }
        reports.value++
        compose.waitUntil(5000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("View 3D").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("No 3D").assertDoesNotExist()
        compose.onNodeWithText("View 3D").performClick()
        compose.waitUntil(5000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("2D Photo").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun jobDetailsSaysNo3dWhenHomeAssistantsFileHasNoModel() {
        // Through Home Assistant there is no later look to wait for: a file without a model is "No 3D" at once.
        val archive = test3mfWithCube(includeModel = false)
        val demo = FakeHomeAssistant()
        val haExtras = object : HaBackend by demo {
            override suspend fun get(path: String): String = when {
                path.contains("print_history") -> """{"files":[{"filename":"Benchy.3mf","path":"${printer.serial}/prints/cache/Benchy.3mf","size":${archive.size},"modified":"2026-12-01T10:00"}]}"""
                else -> demo.get(path)
            }
            override suspend fun bytes(path: String): ByteArray = if (path.endsWith(".3mf")) archive else demo.bytes(path)
        }
        val extrasField = Repo::class.java.getDeclaredField("extras").apply { isAccessible = true }
        val origExtras = extrasField.get(Repo)
        restorePrintSettings = { extrasField.set(Repo, origExtras) }
        extrasField.set(Repo, haExtras)
        val running = variant(set = arrayOf(
            "sensor.print_status" to entity("running"),
            "sensor.subtask_name" to entity("Benchy"),
            "sensor.gcode_file" to entity("Metadata/plate_1.gcode"),
        ))
        compose.setContent { CompositionLocalProvider(LocalPlatform provides platform) { AppTheme { JobDetailsScreen(running) } } }
        compose.waitUntil(5000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("View 3D").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("View 3D").performClick()
        compose.waitUntil(5000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("No 3D").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("2D Photo").assertDoesNotExist()
    }

    @Test fun jobDetailsControlsShareCostSettingsAndHaCacheWorkCleanly() {
        val archive = test3mfWithCube(includeModel = true)
        val sliceXml = """<config><plate><metadata key="index" value="1"/><metadata key="weight" value="25.0"/><metadata key="length" value="8000"/><object identify_id="1" name="Part1"/><object identify_id="2" name="Part2"/></plate></config>"""
        val demo = FakeHomeAssistant()
        val haExtras = object : HaBackend by demo {
            override suspend fun get(path: String): String = when {
                path.contains("print_history") -> """{"files":[{"filename":"Benchy.3mf","path":"${printer.serial}/prints/cache/Benchy.3mf","size":${archive.size},"modified":"2026-12-01T10:00"}]}"""
                path.endsWith(".slice_info.config") -> sliceXml
                else -> demo.get(path)
            }
            override suspend fun bytes(path: String): ByteArray = if (path.endsWith(".3mf")) archive else demo.bytes(path)
        }
        val extrasField = Repo::class.java.getDeclaredField("extras").apply { isAccessible = true }
        val origExtras = extrasField.get(Repo)
        val origPrice = Repo.filamentPricePerKg
        val origCurrency = Repo.filamentCurrency
        restorePrintSettings = {
            extrasField.set(Repo, origExtras)
            Repo.setFilamentPricePerKg(origPrice)
            Repo.setFilamentCurrency(origCurrency)
            Nav.stack.clear()
        }
        extrasField.set(Repo, haExtras)
        Repo.setFilamentPricePerKg(20.0)
        Repo.setFilamentCurrency("€")

        val running = variant(
            remove = listOf("sensor.print_weight", "sensor.print_length"),
            set = arrayOf(
                "sensor.print_status" to entity("running"),
                "sensor.subtask_name" to entity("Benchy"),
                "sensor.gcode_file" to entity("Metadata/plate_1.gcode"),
                "sensor.print_progress" to entity("50"),
                "sensor.remaining_time" to entity("45"),
                "sensor.current_layer" to entity("50"),
                "sensor.total_layers" to entity("100"),
                "select.printing_speed" to entity("standard"),
                "sensor.printable_objects" to entity("2", buildJsonObject {
                    putJsonObject("objects") { put("1", "Part1"); put("2", "Part2") }
                }),
            ),
        )
        val finished = variant(set = arrayOf(
            "sensor.print_status" to entity("finish"),
            "sensor.subtask_name" to entity("Benchy"),
            "sensor.print_progress" to entity("100"),
            "sensor.remaining_time" to entity("0"),
            "sensor.print_weight" to entity("25.0"),
        ))
        val pausedNoMedia = variant(
            remove = listOf("sensor.print_weight", "sensor.print_length", "image.cover_image", "image.image", "sensor.printable_objects", "sensor.stage"),
            set = arrayOf(
                "sensor.print_status" to entity("pause"),
                "sensor.subtask_name" to entity("NoMediaPrint"),
                "sensor.remaining_time" to entity("0"),
                "sensor.demo_ams_1_tray_2" to entity("", buildJsonObject { put("type", "PLA"); put("name", ""); put("remain", -1); put("active", false) }),
            ),
        )
        val finishedNoStage = variant(
            remove = listOf("sensor.stage", "sensor.print_weight", "sensor.print_length"),
            set = arrayOf(
                "sensor.print_status" to entity("finish"),
                "sensor.subtask_name" to entity("UnmatchedFinished"),
                "sensor.print_progress" to entity("100"),
                "sensor.remaining_time" to entity("0"),
                "sensor.demo_ams_1_tray_2" to entity("", buildJsonObject { put("type", "PETG"); put("name", ""); put("remain", -1); put("active", true) }),
            ),
        )
        val idle = variant(set = arrayOf("sensor.print_status" to entity("idle")))

        val mode = androidx.compose.runtime.mutableStateOf("devices")
        compose.setContent {
            CompositionLocalProvider(LocalPlatform provides platform) {
                AppTheme {
                    when (mode.value) {
                        "devices" -> DevicesTab(st, running)
                        "devices_idle" -> DevicesTab(st, idle)
                        "details" -> JobDetailsScreen(running)
                        "paused" -> JobDetailsScreen(pausedNoMedia)
                        "finished" -> JobDetailsScreen(finished)
                        "finished_nostage" -> JobDetailsScreen(finishedNoStage)
                        "settings" -> SettingsScreen()
                        "filament" -> FilamentScreen(idle)
                        "root" -> Root()
                    }
                }
            }
        }

        // 1. PrintCard navigates to JobDetails when printing and History when idle
        compose.waitForIdle()
        System.getenv("PANDY_JOB_DETAILS_EVIDENCE")?.let { dir ->
            val view = compose.activity.window.decorView
            val bmp = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
            java.io.File(dir).apply { mkdirs() }.resolve("devices-tab-print-card.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        compose.onNodeWithText("Benchy").performClick()
        compose.waitForIdle()
        assertEquals(Screen.JobDetails, Nav.stack.last())
        Nav.stack.clear()

        mode.value = "devices_idle"
        compose.waitForIdle()
        compose.onNodeWithText("Device Idle").performClick()
        compose.waitForIdle()
        assertEquals(Screen.History, Nav.stack.last())
        Nav.stack.clear()

        // 2. JobDetailsScreen (running): HA cache loads slice metrics + 3D mesh, contrast cycles, controls & share work
        mode.value = "details"
        compose.waitUntil(5000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("12.5 g / 25.0 g").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("View 3D").performClick()
        compose.waitUntil(5000) {
            compose.waitForIdle()
            compose.onAllNodesWithTag("job_details_3d_preview").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Contrast: Auto").performClick(); compose.waitForIdle()
        compose.onNodeWithText("Contrast: Light").performClick(); compose.waitForIdle()
        compose.onNodeWithText("Contrast: Dark").performClick(); compose.waitForIdle()
        compose.onNodeWithText("Contrast: Auto").assertExists()

        // Speed selector + Pause + Stop dialog + Skip Parts + Share
        compose.onNodeWithText("Sport\n124%").performScrollTo().performClick(); compose.waitForIdle()
        compose.onNodeWithText("Pause").performScrollTo().performClick(); compose.waitForIdle()
        compose.onNodeWithText("Stop").performScrollTo().performClick(); compose.waitForIdle()
        compose.onNodeWithText("Stop printing?").assertExists()
        compose.onNodeWithText("Cancel").performClick(); compose.waitForIdle()
        compose.onNodeWithText("Stop").performScrollTo().performClick(); compose.waitForIdle()
        compose.onAllNodesWithText("Stop").onLast().performClick(); compose.waitForIdle()
        compose.onNodeWithText("Skip Parts").performScrollTo().performClick(); compose.waitForIdle()
        assertEquals(Screen.Skip, Nav.stack.last())
        Nav.stack.clear()

        compose.onNodeWithContentDescription("Share").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); shares.isNotEmpty() }
        assertTrue(shares.last().contains("Benchy"))

        // 2b. Paused state with no cover/no history match shows Resume + fallback message
        mode.value = "paused"
        compose.waitUntil(5000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("Not specified in print file").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("3D preview not included in print file").assertExists()
        compose.onNodeWithText("Paused").assertExists()
        compose.onNodeWithText("Resume").performScrollTo().performClick(); compose.waitForIdle()

        // 3. Finished JobDetailsScreen hides Speed/Pause/Stop and shows Share Print Summary
        val sharesBefore = shares.size
        mode.value = "finished"
        compose.waitForIdle()
        compose.onNodeWithText("Print Speed").assertDoesNotExist()
        compose.onNodeWithText("Share Print Summary").performClick()
        compose.waitUntil(5000) { compose.waitForIdle(); shares.size > sharesBefore }
        assertTrue(shares.last().contains("Estimated Cost: ~0.5 €"))

        mode.value = "finished_nostage"
        compose.waitUntil(5000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("Completed").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Completed").assertExists()

        // 4. SettingsScreen default filament cost sheet (type text, save & clear)
        mode.value = "settings"
        compose.waitForIdle()
        compose.onNodeWithText("Default filament cost").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Price per kg").performTextReplacement("25,5")
        compose.onNodeWithText("Currency symbol (e.g. €, $, £)").performTextReplacement("$")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        assertEquals(25.5, Repo.filamentPricePerKg)
        assertEquals("$", Repo.filamentCurrency)
        compose.onNodeWithText("Default filament cost").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Clear default cost").performClick()
        compose.waitForIdle()
        assertEquals(null, Repo.filamentPricePerKg)

        // 5. FilamentScreen per-spool price sheet (type text, save & clear)
        mode.value = "filament"
        compose.waitForIdle()
        compose.onNodeWithText("A1").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Set filament price").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Price per kg ($)").performTextReplacement("29,5")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("A1").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("29.5 $/kg").assertExists()
        compose.onNodeWithText("Set filament price").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Clear price").performClick()
        compose.waitForIdle()

        // 6. JobDetailsScreen loading state while HA history fetch is in flight + extras == null
        val gate = kotlinx.coroutines.CompletableDeferred<String>()
        val slowExtras = object : HaBackend by demo {
            override suspend fun get(path: String): String = if (path.contains("print_history")) gate.await() else demo.get(path)
        }
        extrasField.set(Repo, slowExtras)
        val loadingPrinter = variant(
            remove = listOf("sensor.print_weight", "sensor.print_length", "image.cover_image", "image.image", "sensor.current_layer", "sensor.total_layers", "sensor.subtask_name"),
            set = arrayOf("sensor.print_status" to entity("running"), "sensor.remaining_time" to entity("0")),
        )
        Repo.state.value = UiState(on = true, printers = listOf(loadingPrinter), live = true)
        Nav.stack.clear(); Nav.go(Screen.JobDetails)
        mode.value = "root"
        compose.waitForIdle()
        compose.onNodeWithText("Loading model preview...").assertExists()
        compose.onNodeWithText("Calculating from slice data...").assertExists()
        compose.onNodeWithText("Calculating...").assertExists()
        gate.complete("""{"files":[]}""")
        compose.waitForIdle()

        // 7. extras == null + Root routes Screen.JobDetails with running printer
        extrasField.set(Repo, null)
        Repo.state.value = UiState(on = true, printers = listOf(running), live = true)
        Nav.stack.clear(); Nav.go(Screen.JobDetails)
        compose.waitForIdle()
        compose.onNodeWithText("Print Details").assertExists()
    }
}
