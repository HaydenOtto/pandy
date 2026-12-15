// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.ui.*

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gccammelli.pandy.studio.LocalPlatform
import io.github.gccammelli.pandy.studio.studio.Studio
import kotlinx.coroutines.launch

/**
 * Studio's first screen. With nothing open it asks what to print: open a file, one opened lately, or a sample. With a
 * project open it shows that project and what can be done with it. [printer] is the connected printer, for its state.
 */
@Composable
fun Home(studio: Studio, nav: StudioNav, printer: io.github.gccammelli.pandy.Printer? = null,
         samples: List<Pair<String, suspend () -> io.github.gccammelli.pandy.studio.model.Mesh>> = Samples.all) {
    val platform = LocalPlatform.current
    val scope = rememberCoroutineScope()
    var engineSheet by remember { mutableStateOf(false) }
    var printerSheet by remember { mutableStateOf(false) }
    /** What "Open another" or a recent file will open once the user has agreed to replace the project. */
    var replaceWith by remember { mutableStateOf<(() -> Unit)?>(null) }
    val open = studio.scene.allObjects.isNotEmpty()
    var loadingSample by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().background(C.Bg).verticalScroll(rememberScrollState()).statusBarsPadding().padding(horizontal = 16.dp)) {
        Gap(22.dp)
        T("What are you printing?", 26.sp, weight = FontWeight.Bold, lh = 30.sp)
        Gap(4.dp)
        T("Open a model, arrange it, slice it and send it to your printer.", 14.sp, C.Sub, lh = 19.sp)
        Gap(16.dp)
        if (open) Card(radius = 16.dp) {
            T("Current project", 15.sp, C.Sub, FontWeight.Medium)
            Gap(2.dp)
            T(projectSummary(studio), 18.sp, weight = FontWeight.Bold)
            Gap(12.dp)
            AccentButton("Continue") { nav.go(StudioScreen.Plate) }
            Gap(8.dp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HomeAction("Add a model", Icons.Default.Add, Modifier.weight(1f)) { scope.launch { addToProject(platform, studio, nav) } }
                HomeAction("Open another", Icons.Default.FileOpen, Modifier.weight(1f)) { replaceWith = { scope.launch { openProject(platform, studio, nav) } } }
            }
        } else AccentButton("Open a file") { scope.launch { openProject(platform, studio, nav) } }
        StudioSession.notice?.let { Gap(8.dp); T(it, 13.sp, C.Red) }
        if (StudioSession.pluginUpdate != null) { Gap(16.dp); UpdateSlicer(onClose = { StudioSession.pluginUpdate = null }) }
        val recent = StudioSession.recents?.files.orEmpty()
        if (recent.isNotEmpty()) {
            Gap(18.dp)
            T("Recently opened", 15.sp, C.Sub, FontWeight.Medium, Modifier.padding(start = 4.dp))
            Gap(8.dp)
            Card(padding = PaddingValues(0.dp)) {
                val now = remember(recent) { kotlin.time.Clock.System.now().toEpochMilliseconds() }
                recent.forEachIndexed { i, file ->
                    if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(C.Line))
                    Row(Modifier.fillMaxWidth().clickable { if (open) replaceWith = { openRecent(studio, nav, file) } else openRecent(studio, nav, file) }
                        .padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(C.Fill), contentAlignment = Alignment.Center) { SampleIcon("Cube", Modifier.size(22.dp)) }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            T(file.name, 15.sp, maxLines = 1)
                            T("${openedAgo(file.at, now)} · ${fileSize(file.size)}", 12.5.sp, C.Sub)
                        }
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = C.Faint, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
        Gap(18.dp)
        T(if (open) "Add a sample" else "Nothing to print yet? Try one of these", 15.sp, C.Sub, FontWeight.Medium, Modifier.padding(start = 4.dp))
        Gap(8.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            samples.forEach { (name, load) ->
                // Undispatched: a sample that is drawn on the spot is on the plate before the tap returns; Benchy is read from the app first.
                Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(C.Card).clickable(enabled = loadingSample == null) {
                    if (loadingSample != null) return@clickable // a second tap, before the tile has been drawn as busy
                    loadingSample = name // while one is being read, another would put it on the plate twice
                    scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        try {
                            val mesh = load()
                            studio.addSample(name, mesh); StudioSession.showPlate(nav)
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e // the screen was left while it was read
                            StudioSession.notice = "Couldn't open $name: ${e.message ?: e}"
                        } finally {
                            loadingSample = null
                        }
                    }
                }
                    .padding(vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    SampleIcon(name, Modifier.size(38.dp))
                    Gap(6.dp); T(name, 13.sp)
                }
            }
        }
        Gap(20.dp)
        Card(padding = PaddingValues(0.dp)) {
            val p = studio.printer
            NavRow(printerRowLabel(printer), p?.name?.removePrefix("Bambu Lab ")?.let { name -> io.github.gccammelli.pandy.nozzleFlowLabel(studio.nozzleVolumeTypes(), short = true)?.let { "$name · $it" } ?: name } ?: if (studio.loadError != null) "Unavailable" else "Loading…",
                leading = { Icon(Icons.Default.Print, null, tint = printerRowTint(printer), modifier = Modifier.size(22.dp)) }) { printerSheet = true }
            Box(Modifier.fillMaxWidth().height(1.dp).background(C.Line))
            NavRow("Slicing engine", studio.engine?.let { "${it.name} ${it.version}".trim() } ?: if (studio.loadError != null) "Unavailable" else "Loading…",
                leading = { Icon(Icons.Default.Verified, null, tint = C.Ok, modifier = Modifier.size(22.dp)) }) { engineSheet = true }
        }
        studio.loadError?.let {
            Gap(8.dp); T("Couldn't load slicer profiles: $it", 13.sp, C.Red)
            Gap(8.dp); OutlineButton("Try again", C.Accent) { studio.load() }
        }
        Gap(28.dp)
    }
    if (engineSheet) Sheet({ engineSheet = false }, "Slicing engine", confirm = null) {
        studio.engines.forEach { choice ->
            Radio(studio.engine?.id == choice.id, "${choice.name} ${choice.version}", enabled = !studio.loading && studio.state !is io.github.gccammelli.pandy.studio.studio.SliceState.Running) {
                runCatching { studio.chooseEngine(choice.id) }.onSuccess {
                    if (it != null) StudioSession.print = null
                    engineSheet = false
                }.onFailure { StudioSession.notice = it.message }
            }
        }
        if (studio.loading || studio.state is io.github.gccammelli.pandy.studio.studio.SliceState.Running) {
            Gap(8.dp); T("Wait for the current operation to finish before changing engines.", 13.sp, C.Sub)
        }
        Gap(12.dp)
        T("Changing engines keeps your models and resets print settings, filaments and model filament assignments to that engine’s defaults.", 13.sp, C.Sub)
        Gap(12.dp)
        if (!studio.loading && studio.state !is io.github.gccammelli.pandy.studio.studio.SliceState.Running) studio.engine?.let { current ->
            OutlineButton("Reload profiles", C.Accent) {
                runCatching { studio.chooseEngine(current.id, reload = true) }.onSuccess {
                    StudioSession.print = null; engineSheet = false
                }.onFailure { StudioSession.notice = it.message }
            }
            Gap(8.dp)
        }
        OutlineButton("About this engine", C.Accent) { engineSheet = false; nav.go(StudioScreen.About) }
    }
    if (printerSheet) PrinterSheet(studio) { printerSheet = false }
    // Opening another file replaces this project, which can't be got back: said before anything is picked or opened.
    replaceWith?.let { go ->
        Sheet({ replaceWith = null }, "Open another project?", confirm = "Open another", onConfirm = { replaceWith = null; go() }) {
            T("It takes the place of this one: ${projectSummary(studio)} will be removed. Projects can't be saved yet.", 15.sp, C.Sub, lh = 20.sp)
        }
    }
}

/** "Printer", or the connected printer's state: "Printer · Idle", "Printer · Printing 42%", "Printer · Offline". */
internal fun printerRowLabel(p: io.github.gccammelli.pandy.Printer?): String = when {
    p == null -> "Printer"
    !p.online -> "Printer · Offline"
    p.printing -> "Printer · ${if (p.paused) "Paused" else "Printing"} ${p.progress}%"
    else -> "Printer · Idle"
}

@Composable
private fun printerRowTint(p: io.github.gccammelli.pandy.Printer?): Color = when {
    p == null -> C.Accent
    !p.online -> C.Faint
    p.printing -> C.Orange
    else -> C.Ok
}

/** One of the lesser actions under the current project's main button. */
@Composable
private fun HomeAction(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier, onClick: () -> Unit) =
    Box(modifier.height(44.dp).clip(RoundedCornerShape(22.dp)).background(C.Fill).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = C.Accent, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
            T(label, 15.sp, C.Text, FontWeight.Medium)
        }
    }

/** Pandy Studio's mark: a magenta plate with a sliced layer stack. */
@Composable
fun Logo(modifier: Modifier) = Canvas(modifier.clip(RoundedCornerShape(12.dp)).background(C.Accent)) {
    val w = size.width; val h = size.height
    for (i in 0 until 4) {
        val y = h * (.68f - i * .13f); val inset = w * (.2f + i * .06f)
        drawRoundRect(Color.White.copy(alpha = .55f + i * .15f), Offset(inset, y), androidx.compose.ui.geometry.Size(w - 2 * inset, h * .08f),
            androidx.compose.ui.geometry.CornerRadius(h * .04f))
    }
    drawRect(Color.White.copy(alpha = .3f), Offset(w * .12f, h * .8f), androidx.compose.ui.geometry.Size(w * .76f, h * .04f))
}

@Composable
private fun SampleIcon(name: String, modifier: Modifier) {
    val accent = C.Accent
    Canvas(modifier) {
        val w = size.width; val h = size.height; val s = Stroke(width = w * .07f)
        when (name) {
            "Cube" -> { val p = Path().apply { moveTo(w * .5f, h * .1f); lineTo(w * .9f, h * .3f); lineTo(w * .9f, h * .75f); lineTo(w * .5f, h * .95f); lineTo(w * .1f, h * .75f); lineTo(w * .1f, h * .3f); close() }
                drawPath(p, accent.copy(alpha = .18f)); drawPath(p, accent, style = s)
                drawLine(accent, Offset(w * .1f, h * .3f), Offset(w * .5f, h * .5f), s.width); drawLine(accent, Offset(w * .9f, h * .3f), Offset(w * .5f, h * .5f), s.width)
                drawLine(accent, Offset(w * .5f, h * .5f), Offset(w * .5f, h * .95f), s.width) }
            "Gear" -> { drawCircle(accent.copy(alpha = .18f), w * .38f); drawCircle(accent, w * .38f, style = s); drawCircle(accent, w * .12f, style = s)
                for (i in 0 until 8) { val a = i * kotlin.math.PI / 4; drawLine(accent, Offset(w / 2 + (w * .38f * kotlin.math.cos(a)).toFloat(), h / 2 + (w * .38f * kotlin.math.sin(a)).toFloat()),
                    Offset(w / 2 + (w * .48f * kotlin.math.cos(a)).toFloat(), h / 2 + (w * .48f * kotlin.math.sin(a)).toFloat()), w * .1f) } }
            "Benchy" -> { // the boat from the side: hull, cabin, chimney
                val hull = Path().apply { moveTo(w * .04f, h * .56f); lineTo(w * .96f, h * .56f); lineTo(w * .8f, h * .88f); lineTo(w * .2f, h * .88f); close() }
                drawPath(hull, accent.copy(alpha = .18f)); drawPath(hull, accent, style = s)
                val cabin = Path().apply { moveTo(w * .34f, h * .56f); lineTo(w * .34f, h * .26f); lineTo(w * .7f, h * .26f); lineTo(w * .7f, h * .56f) }
                drawPath(cabin, accent, style = s)
                drawLine(accent, Offset(w * .28f, h * .26f), Offset(w * .76f, h * .26f), s.width)
                drawLine(accent, Offset(w * .58f, h * .26f), Offset(w * .58f, h * .08f), s.width * 1.6f) }
            "Pandy" -> { // a panda's face: ears, head, eye patches, nose
                drawCircle(accent, w * .14f, Offset(w * .22f, h * .22f)); drawCircle(accent, w * .14f, Offset(w * .78f, h * .22f))
                drawCircle(accent.copy(alpha = .18f), w * .38f, Offset(w * .5f, h * .56f)); drawCircle(accent, w * .38f, Offset(w * .5f, h * .56f), style = s)
                drawOval(accent, Offset(w * .26f, h * .42f), androidx.compose.ui.geometry.Size(w * .17f, h * .22f))
                drawOval(accent, Offset(w * .57f, h * .42f), androidx.compose.ui.geometry.Size(w * .17f, h * .22f))
                drawCircle(accent, w * .05f, Offset(w * .5f, h * .7f)) }
            "Vase" -> { val p = Path().apply { moveTo(w * .35f, h * .05f); cubicTo(w * .1f, h * .4f, w * .05f, h * .7f, w * .3f, h * .95f); lineTo(w * .7f, h * .95f)
                cubicTo(w * .95f, h * .7f, w * .9f, h * .4f, w * .65f, h * .05f); close() }; drawPath(p, accent.copy(alpha = .18f)); drawPath(p, accent, style = s) }
            else -> { drawCircle(accent.copy(alpha = .18f), w * .42f); drawCircle(accent, w * .42f, style = s); drawCircle(C.Card, w * .16f); drawCircle(accent, w * .16f, style = s) }
        }
    }
}

@Composable
fun Dot(color: Color, size: Int = 18, ring: Boolean = false) = Box(Modifier.size(size.dp).clip(CircleShape).background(color)
    .let { if (ring) it.background(Color.Transparent) else it })
