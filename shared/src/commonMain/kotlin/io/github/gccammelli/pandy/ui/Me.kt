package io.github.gccammelli.pandy.ui

import io.github.gccammelli.pandy.externalSpool
import io.github.gccammelli.pandy.externalBadge
import io.github.gccammelli.pandy.H3C_PRINT_BLOCK
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LocalCafe
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.ViewInAr
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gccammelli.pandy.CachedFile
import io.github.gccammelli.pandy.LocalPlatform
import io.github.gccammelli.pandy.Printer
import io.github.gccammelli.pandy.REPO_URL
import io.github.gccammelli.pandy.Repo
import io.github.gccammelli.pandy.UiState
import io.github.gccammelli.pandy.VideoPlayer
import io.github.gccammelli.pandy.autoMapping
import io.github.gccammelli.pandy.ensureOnPrinter
import io.github.gccammelli.pandy.isSingleSlot
import io.github.gccammelli.pandy.slotForTrayId
import io.github.gccammelli.pandy.startPrint
import io.github.gccammelli.pandy.printHistory
import io.github.gccammelli.pandy.sliceInfo
import io.github.gccammelli.pandy.timelapses

// ---------- Me ----------

@Composable
fun MeTab(st: UiState) {
    val pl = LocalPlatform.current
    Column(Modifier.fillMaxSize().background(C.Bg).statusBarsPadding().verticalScroll(rememberScrollState()).padding(14.dp)) {
        Gap(8.dp)
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.Card).clickable { Nav.go(Screen.Settings) }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            PandaMark(Modifier.size(52.dp))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                T(if (Repo.demo) "Demo" else if (Repo.direct) "Direct connection" else "Home Assistant", 18.sp, weight = FontWeight.Bold)
                T(if (Repo.demo) "A pretend printer" else if (Repo.direct) (Repo.lan?.ip ?: "") + if (Repo.haUrl != null) " + Home Assistant" else "" else Repo.haUrl ?: "", 12.sp, C.Sub)
            }
            T("${st.printers?.size ?: 0} printer${if (st.printers?.size == 1) "" else "s"}", 12.sp, C.Sub)
        }
        Gap(12.dp)
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.Card).padding(vertical = 14.dp)) {
            Shortcut(Icons.Outlined.History, "Printing\nHistory", Modifier.weight(1f)) { Nav.go(Screen.History) }
            Shortcut(Icons.Outlined.Videocam, "Timelapse", Modifier.weight(1f)) { Nav.go(Screen.Files) }
            SiteMenuBox(Modifier.weight(1f), onClick = { Nav.tab = 0 }) { ShortcutContent(Icons.Outlined.ViewInAr, "Models") }
            Shortcut(Icons.Outlined.Folder, "Filament", Modifier.weight(1f)) { Nav.go(Screen.Filament) }
        }
        Gap(12.dp)
        Group {
            NavRow("Learning", leading = { SmallIcon(Icons.AutoMirrored.Outlined.MenuBook, C.Text, 20.dp) }) { pl.openUrl("https://wiki.bambulab.com") }
            NavRow("Support Center", leading = { SmallIcon(Icons.AutoMirrored.Outlined.HelpOutline, C.Text, 20.dp) }) { pl.openUrl("$REPO_URL/issues") }
            NavRow("Buy me a coffee", leading = { SmallIcon(Icons.Outlined.LocalCafe, C.Text, 20.dp) }) { pl.openUrl(io.github.gccammelli.pandy.DONATE_URL) }
            NavRow("About Pandy", leading = { SmallIcon(Icons.Outlined.Info, C.Text, 20.dp) }) { Nav.go(Screen.About) }
            NavRow("Settings", leading = { SmallIcon(Icons.Outlined.Settings, C.Text, 20.dp) }) { Nav.go(Screen.Settings) }
        }
    }
}

@Composable
private fun Shortcut(icon: ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) =
    Box(modifier.clickable(onClick = onClick)) { ShortcutContent(icon, label) }

@Composable
private fun ShortcutContent(icon: ImageVector, label: String) =
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(24.dp), tint = C.Text)
        Gap(6.dp)
        T(label, 11.sp, C.Text, align = androidx.compose.ui.text.style.TextAlign.Center, lh = 13.sp)
    }

// ---------- Print history ----------

/**
 * Printing History: the prints the integration cached (its file cache must be on). Tap one to print it again: the
 * integration copies it back to the printer if needed, then starts it.
 */
@Composable
fun HistoryScreen(p: Printer) {
    val pl = LocalPlatform.current
    val scope = rememberCoroutineScope()
    val sharing = remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    val files by produceState<Result<List<CachedFile>>?>(null, p.serial, reload) { value = runCatching { needHa().printHistory(p.serial) } }
    var open by remember { mutableStateOf<CachedFile?>(null) }
    Page("History", { Nav.back() }) {
        when (val r = files) {
            null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = C.Accent) }
            else -> r.fold({ list ->
                if (list.isEmpty()) Column { Empty("No prints yet"); SetupNote("Pandy lists the prints Home Assistant's Bambu Lab integration keeps. Turn on its file cache: Settings → Devices → Bambu Lab → Configure.", "docs/setup.md#file-cache", Modifier.padding(16.dp)) }
                else androidx.compose.foundation.lazy.LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(list.size, key = { list[it].path }) { i ->
                        val item = list[i]
                        HistoryRow(item, onShare = { shareHistoryItem(scope, pl, p, item, sharing) }) { open = item }
                    }
                }
            }, { e -> if (Repo.extras == null) NeedsHa("Printing history") else Empty(e.message ?: "Couldn't load the history") })
        }
    }
    open?.let { f -> ReprintSheet(p, f) { open = null } }
}

/** Fetches the thumbnail and opens the share sheet; [busy] ignores further taps until the sheet is up (a double tap would open two). */
private fun shareHistoryItem(
    scope: kotlinx.coroutines.CoroutineScope,
    pl: io.github.gccammelli.pandy.PlatformUi,
    p: Printer,
    f: CachedFile,
    busy: androidx.compose.runtime.MutableState<Boolean>,
    plate: Int? = null
) {
    if (busy.value) return
    busy.value = true
    scope.launch {
        try {
            val bytes = f.thumbUrl?.let { url -> runCatching { Repo.ha?.bytes(url) }.getOrNull() }
            val plateLine = if (plate != null) "\n• Plate $plate" else ""
            val text = "Print from ${p.name}:\n• ${f.title}$plateLine\n• Date: ${f.modified.take(16).replace('T', ' ')}"
            pl.share(text, bytes, f.title)
        } finally { busy.value = false }
    }
}

@Composable
private fun HistoryRow(f: CachedFile, onShare: () -> Unit, onClick: () -> Unit) = Card(padding = PaddingValues(10.dp), onClick = onClick) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(76.dp).clip(RoundedCornerShape(8.dp)).background(C.Fill), contentAlignment = Alignment.Center) {
            if (f.thumbUrl != null) HaImage(f.thumbUrl, Modifier.fillMaxSize().padding(4.dp))
            else T("3MF", 12.sp, C.Faint, FontWeight.Bold)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            T(f.title, 15.sp, weight = FontWeight.Medium, maxLines = 2)
            Gap(4.dp)
            T(f.modified.take(16).replace('T', ' '), 12.sp, C.Sub)
            T(sizeText(f.size), 12.sp, C.Sub)
        }
        Box(Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onShare), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Share, "Share", tint = C.Sub, modifier = Modifier.size(20.dp))
        }
    }
}

fun sizeText(b: Long) = when { b >= 1_048_576 -> "${(b / 104_857.6).toInt() / 10.0} MB"; b >= 1024 -> "${b / 1024} KB"; else -> "$b B" }

/** Print again: plate, filament mapping to the AMS, and Handy's print options. */
@Composable
fun ReprintSheet(p: Printer, f: CachedFile, close: () -> Unit) {
    val err = errorToast()
    val infoState by produceState<Pair<Boolean, io.github.gccammelli.pandy.SliceInfo?>>(false to null, f.path) {
        value = true to Repo.extras?.sliceInfo(f)
    }
    val infoLoaded = infoState.first
    val info = infoState.second
    var timelapse by remember { mutableStateOf(Repo.timelapseDefault) }
    var leveling by remember { mutableStateOf(true) }
    var flow by remember { mutableStateOf(true) } // on by default, as in Handy
    var busy by remember { mutableStateOf(false) }
    val filaments = info?.filaments.orEmpty()
    val mapping = info?.let { autoMapping(p, it.filaments) }
    val missingMapping = filaments.isNotEmpty() && mapping == null
    val canSend = p.model != "H3C" && infoLoaded && info != null && !busy && !p.printing && !missingMapping
    Sheet(close, "Print", centeredTitle = true, confirm = if (busy) "Sending…" else "Send", confirmEnabled = canSend, onConfirm = {
        if (busy || !canSend) return@Sheet // a second tap can arrive before the button redraws as disabled
        busy = true
        Repo.act({ err(it); busy = false }) {
            val path = needHa().ensureOnPrinter(p.serial, f)
            startPrint(p, path, info.plate, mapping, timelapse, leveling, flow)
            busy = false
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { close(); Nav.stack.clear(); Nav.tab = 1 }
        }
    }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(64.dp).clip(RoundedCornerShape(8.dp)).background(C.Fill)) { HaImage(f.thumbUrl, Modifier.fillMaxSize().padding(4.dp)) }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) { T(f.title, 15.sp, weight = FontWeight.Medium, maxLines = 2); T("Plate ${info?.plate ?: 1}", 12.sp, C.Sub) }
            val pl = LocalPlatform.current
            val scope = rememberCoroutineScope()
            val sharing = remember { mutableStateOf(false) }
            Box(Modifier.size(40.dp).clip(CircleShape).clickable {
                shareHistoryItem(scope, pl, p, f, sharing, plate = info?.plate ?: 1)
            }, contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Share, "Share", tint = C.Text, modifier = Modifier.size(20.dp))
            }
        }
        if (p.model == "H3C") T(H3C_PRINT_BLOCK, 13.sp, C.Sub, modifier = Modifier.padding(top = 12.dp))
        else if (!infoLoaded) T("Reading print settings…", 13.sp, C.Sub, modifier = Modifier.padding(top = 12.dp))
        else if (info == null) T("Print settings could not be read, so this print is disabled.", 13.sp, C.Orange, modifier = Modifier.padding(top = 12.dp))
        else if (missingMapping) T("Load matching filament before sending this print.", 13.sp, C.Orange, modifier = Modifier.padding(top = 12.dp))
        val fil = filaments
        if (fil.isNotEmpty()) {
            Gap(16.dp)
            T("Filament", 14.sp, weight = FontWeight.Medium)
            Gap(8.dp)
            val map = mapping
            fil.forEachIndexed { i, x ->
                Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    SpoolDot(Color(io.github.gccammelli.pandy.hexColor(x["color"])))
                    Spacer(Modifier.width(8.dp)); T(x["type"] ?: "?", 13.sp, modifier = Modifier.width(60.dp))
                    T("→", 13.sp, C.Sub); Spacer(Modifier.width(8.dp))
                    val t = map?.getOrNull(i)
                    val ext = t?.let(p::externalSpool) // 254/255: an external holder has no AMS tray to look up
                    if (ext != null) {
                        SpoolDot(Color(ext.color))
                        Spacer(Modifier.width(8.dp)); T("${p.externalBadge(ext.slot)} ${ext.type}", 13.sp)
                    } else if (t == null || t in 247..255) T("External spool", 13.sp, C.Sub)
                    else {
                        val match = p.ams.asSequence().mapNotNull { (a, spools) -> a.slotForTrayId(t)?.let { a to spools.getOrNull(it) } }.firstOrNull()
                        val a = match?.first
                        val s = match?.second
                        val slot = a?.slotForTrayId(t)
                        SpoolDot(Color(s?.color ?: 0xFFDDDDDD))
                        Spacer(Modifier.width(8.dp)); T(if (a?.model == "AMS 3H") "Tool ${slot?.plus(1)} ${s?.type.orEmpty()}" else if (a?.isSingleSlot() == true) "HT ${s?.type.orEmpty()}" else "${a?.let { 'A' + it.index - 1 }}${slot?.plus(1) ?: ""} ${s?.type.orEmpty()}", 13.sp)
                    }
                }
            }
        }
        Gap(12.dp)
        ToggleLine("Bed leveling", leveling) { leveling = it }
        ToggleLine("Flow dynamics calibration", flow) { flow = it }
        ToggleLine("Timelapse", timelapse) { timelapse = it }
    }
}

@Composable
fun ToggleLine(label: String, on: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
    T(label, 14.sp, if (enabled) C.Text else C.Sub, modifier = Modifier.weight(1f)); Toggle(on, enabled, change)
}

// ---------- Files (timelapses and models) ----------

@Composable
fun FilesScreen(p: Printer) {
    var tab by remember { mutableStateOf(0) }
    var reload by remember { mutableStateOf(0) }
    var playing by remember { mutableStateOf<CachedFile?>(null) }
    var open by remember { mutableStateOf<CachedFile?>(null) }
    Page("Files", { Nav.back() }) {
        Row(Modifier.fillMaxWidth().background(C.Card).padding(bottom = 8.dp), horizontalArrangement = Arrangement.Center) {
            listOf("Timelapse", "Model").forEachIndexed { i, l ->
                Column(Modifier.clickable { tab = i }.padding(horizontal = 22.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    T(l, 15.sp, if (tab == i) C.Accent else C.Sub, if (tab == i) FontWeight.Medium else FontWeight.Normal)
                    Gap(4.dp)
                    Box(Modifier.size(24.dp, 2.dp).background(if (tab == i) C.Accent else Color.Transparent))
                }
            }
        }
        val backend = Repo.extras
        val files by produceState<Result<List<CachedFile>>?>(null, backend, tab, p.serial, reload) {
            value = backend?.let { b ->
                try {
                    Result.success(if (tab == 0) b.timelapses(p.serial) else b.printHistory(p.serial))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            } ?: Result.success(emptyList())
        }
        if (backend == null) NeedsHa("Timelapses and models") else when (val result = files) {
            null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = C.Accent) }
            else -> result.fold(
                onSuccess = { list ->
                    if (list.isEmpty()) Empty("No content yet") else androidx.compose.foundation.lazy.LazyColumn(contentPadding = PaddingValues(14.dp)) {
                        val rows = list.chunked(2)
                        items(rows.size) { ri -> val row = rows[ri]
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                row.forEach { f ->
                                    Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(C.Card).clickable { if (tab == 0) playing = f else open = f }) {
                                        Box(Modifier.fillMaxWidth().aspectRatio(if (tab == 0) 16 / 9f else 1f).background(C.Fill)) { HaImage(f.thumbUrl, Modifier.fillMaxSize()) }
                                        Column(Modifier.padding(8.dp)) {
                                            T(f.title, 12.sp, maxLines = 2)
                                            T(sizeText(f.size), 11.sp, C.Sub)
                                        }
                                    }
                                }
                                if (row.size == 1) Spacer(Modifier.weight(1f))
                            }
                            Gap(10.dp)
                        }
                    }
                },
                onFailure = { e ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 80.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        T("Couldn't load ${if (tab == 0) "timelapses" else "files"}", 16.sp, weight = FontWeight.Medium)
                        Gap(8.dp)
                        T(e.message ?: "The connection failed.", 13.sp, C.Sub, align = androidx.compose.ui.text.style.TextAlign.Center)
                        Gap(16.dp)
                        AccentButton("Try again") { reload++ }
                    }
                }
            )
        }
    }
    playing?.let { f ->
        // From Home Assistant it streams; from the printer it's copied to the phone first (FTPS can't stream).
        val url by produceState<String?>(null, f) {
            val x = Repo.extras
            value = if (x is io.github.gccammelli.pandy.DirectPrinter) runCatching { x.localVideo(f.path) }.getOrNull() else x?.let { it.base + f.url }
        }
        Sheet({ playing = null }, f.title, centeredTitle = true, confirm = null) {
            Box(Modifier.fillMaxWidth().aspectRatio(16 / 9f).clip(RoundedCornerShape(8.dp)).background(Color.Black)) {
                if (Repo.demo) T("The demo has no video", 13.sp, Color.White, modifier = Modifier.align(Alignment.Center))
                else if (url == null) CircularProgressIndicator(Modifier.align(Alignment.Center), color = C.Accent)
                else VideoPlayer(url!!, muted = true, modifier = Modifier.fillMaxSize(), onError = {}, controls = true, headers = Repo.authHeaders())
            }
            Gap(20.dp)
        }
    }
    open?.let { f -> ReprintSheet(p, f) { open = null } }
}

// ---------- Settings ----------

@Composable
fun SettingsScreen() {
    val pl = LocalPlatform.current
    var timelapseDefault by remember { mutableStateOf(Repo.timelapseDefault) }
    var showUnavailable by remember { mutableStateOf(Repo.showUnavailable) }
    var showCostSheet by remember { mutableStateOf(false) }
    var costVersion by remember { mutableStateOf(0) }
    Page("Settings", { Nav.back() }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp)) {
            T("Appearance", 13.sp, C.Sub, modifier = Modifier.padding(start = 6.dp, bottom = 6.dp))
            Group {
                listOf("system" to "Follow system", "light" to "Light", "dark" to "Dark").forEach { (k, l) -> Radio(ThemeMode.mode == k, l) { Repo.setTheme(k) } }
                ToggleRow("Show unavailable controls", showUnavailable) {
                    showUnavailable = it
                    Repo.setShowUnavailable(it)
                }
            }
            Gap(16.dp)
            T("Printing", 13.sp, C.Sub, modifier = Modifier.padding(start = 6.dp, bottom = 6.dp))
            Group {
                ToggleRow("Timelapse for new prints", timelapseDefault) {
                    timelapseDefault = it
                    Repo.setTimelapseDefault(it)
                }
                val costLabel = remember(costVersion) {
                    Repo.filamentPricePerKg?.let { "$it ${Repo.filamentCurrency}/kg" } ?: "Not set"
                }
                NavRow("Default filament cost", value = costLabel) { showCostSheet = true }
                if (pl.canNotify && !Repo.demo) {
                    var notify by remember { mutableStateOf(Repo.notify) }
                    ToggleRow("Print notifications", notify) {
                        notify = it
                        Repo.setNotify(it)
                        if (it) pl.requestNotifications()
                        pl.watchInBackground(it)
                    }
                }
            }
            if (pl.canNotify && !Repo.demo) T("Tells you when a print finishes, fails or needs attention. Pandy stays connected in the background, with a small ongoing notification.", 12.sp, C.Sub, lh = 17.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp))
            Gap(16.dp)
            T("Help and feedback", 13.sp, C.Sub, modifier = Modifier.padding(start = 6.dp, bottom = 6.dp))
            Group {
                NavRow("Export diagnostics") {
                    val printer = Repo.state.value.printers?.firstOrNull()
                    val info = io.github.gccammelli.pandy.DiagnosticsInfo(
                        pl.appVersion, "Unknown", null, if (Repo.demo) "demo" else Repo.mode,
                        Repo.directPrinters.size, printer?.info?.model, printer?.info?.firmware,
                        printer?.info?.ams?.map { it.model }.orEmpty(), null
                    )
                    val report = io.github.gccammelli.pandy.diagnosticsReport(info, io.github.gccammelli.pandy.AppLog.snapshot())
                    pl.saveFile("pandy-diagnostics.txt", "text/plain", report.encodeToByteArray()) { error ->
                        pl.toast(error?.message ?: "Diagnostics saved")
                    }
                }
                NavRow("Report a problem") { pl.openUrl("$REPO_URL/issues/new?template=bug.yml") }
                NavRow("Request a feature") { pl.openUrl("$REPO_URL/issues/new?template=feature.yml") }
            }
            T("Review the exported file before sharing it. Reports open in your browser; diagnostics are not attached automatically.", 12.sp, C.Sub, lh = 17.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp))
            Gap(16.dp)
            T("Connection", 13.sp, C.Sub, modifier = Modifier.padding(start = 6.dp, bottom = 6.dp))
            Group {
                if (Repo.direct) Repo.lan?.let { c -> NavRow("Printer", value = "${c.model} · ${c.ip}", chevron = false) }
                if (!Repo.direct && !Repo.demo) NavRow("Direct LAN connection", value = "Add (optional)") { Nav.go(Screen.AddDirect) }
                if (!Repo.demo) {
                    if (Repo.haUrl != null) NavRow("Home Assistant", value = Repo.haUrl + if (Repo.direct) "" else "  (printer too)", chevron = false)
                    else NavRow("Home Assistant", value = "Add (optional)") { Nav.go(Screen.AddHa) }
                    if (Repo.direct && Repo.haUrl != null) NavRow("Remove Home Assistant", labelColor = C.Red, chevron = false) { Repo.removeHa(); Nav.back() }
                }
                if (!Repo.demo) NavRow("Slicer for model prints", value = Repo.slicerUrl ?: if (Repo.haApi != null) "Home Assistant add-on" else "Set up") { Nav.go(Screen.Slicer) }
                NavRow(if (Repo.demo) "Leave the demo" else "Disconnect", labelColor = C.Red, chevron = false) { Nav.stack.clear(); Repo.logout() }
            }
        }
    }
    if (showCostSheet) {
        var priceText by remember { mutableStateOf(Repo.filamentPricePerKg?.toString().orEmpty()) }
        var currencyText by remember { mutableStateOf(Repo.filamentCurrency) }
        Sheet({ showCostSheet = false }, "Default filament cost", centeredTitle = true, confirm = "Save", onConfirm = {
            Repo.setFilamentPricePerKg(priceText.trim().replace(',', '.').toDoubleOrNull())
            Repo.setFilamentCurrency(currencyText)
            costVersion++
            showCostSheet = false
        }) {
            androidx.compose.material3.OutlinedTextField(
                priceText,
                { priceText = it.replace(',', '.').take(12) },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { T("Price per kg", 14.sp, C.Sub) },
                placeholder = { T("Leave blank to hide cost", 14.sp, C.Sub) },
            )
            Gap(10.dp)
            androidx.compose.material3.OutlinedTextField(
                currencyText,
                { currencyText = it.take(6) },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { T("Currency symbol (e.g. €, $, £)", 14.sp, C.Sub) },
            )
            Gap(10.dp)
            OutlineButton("Clear default cost", C.Sub, Modifier.fillMaxWidth()) {
                Repo.setFilamentPricePerKg(null)
                costVersion++
                showCostSheet = false
            }
            Gap(8.dp)
        }
    }
}

@Composable
fun AboutScreen() {
    val pl = LocalPlatform.current
    Page("About Pandy", { Nav.back() }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Gap(24.dp)
            PandaMark(Modifier.size(84.dp))
            Gap(12.dp)
            T("Pandy", 24.sp, weight = FontWeight.Bold)
            T("Version ${pl.appVersion}", 13.sp, C.Sub)
            Gap(20.dp)
            T("A Bambu Handy look-alike that works directly over the local network or through Home Assistant. Not made by or affiliated with Bambu Lab.", 14.sp, C.Sub,
                align = androidx.compose.ui.text.style.TextAlign.Center, lh = 20.sp)
            Gap(20.dp)
            T("Developed by Giancarlo Cammelli", 14.sp)
            Gap(20.dp)
            T("Source code and setup guide ›", 14.sp, C.Blue, modifier = Modifier.clickable { pl.openUrl(REPO_URL) }.padding(8.dp))
            T("Buy me a coffee ›", 14.sp, C.Blue, modifier = Modifier.clickable { pl.openUrl(io.github.gccammelli.pandy.DONATE_URL) }.padding(8.dp))
        }
    }
}

// ---------- MakerWorld ----------

/**
 * Models: MakerWorld in a web view, signed in with the user's own Bambu account; "Print" goes through Pandy. A long press on
 * MakerWorld (the tab, or Me's shortcut) switches to Thingiverse or Printables, whose STL files Pandy wraps and slices too.
 */
@Composable
fun ModelsTab() = Column(Modifier.fillMaxSize().background(C.Card).statusBarsPadding()) {
    androidx.compose.runtime.key(Nav.site) { MakerWorld(Modifier.fillMaxSize(), Nav.site) }
}


fun needHa() = Repo.extras ?: throw io.github.gccammelli.pandy.ApiException(io.github.gccammelli.pandy.DirectPrinter.NEEDS_HA)

/** What a Home Assistant-only feature shows in direct mode, with the way to add Home Assistant. */
@Composable
fun NeedsHa(what: String) = Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    Gap(60.dp)
    Icon(Icons.Outlined.History, null, Modifier.size(64.dp), tint = C.Track)
    Gap(16.dp)
    T("$what comes from Home Assistant", 16.sp, weight = FontWeight.Medium, align = androidx.compose.ui.text.style.TextAlign.Center)
    Gap(8.dp)
    T("Pandy talks to your printer directly. Add Home Assistant with the Bambu Lab integration to also get print history, cached files, timelapses and printing models from MakerWorld, Thingiverse and Printables.",
        14.sp, C.Sub, align = androidx.compose.ui.text.style.TextAlign.Center, lh = 20.sp)
    Gap(20.dp)
    AccentButton("Add Home Assistant", Modifier.padding(horizontal = 24.dp)) { Nav.go(Screen.AddHa) }
}
