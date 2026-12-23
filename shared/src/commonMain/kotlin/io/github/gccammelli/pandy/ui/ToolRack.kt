package io.github.gccammelli.pandy.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gccammelli.pandy.*

private val secondary: Color
    @Composable get() = C.Text.copy(alpha = .72f)

/** The AMS 3H has four rear positions, centred between the five front positions. */
@Composable
internal fun RackSlots(p: Printer, a: AmsInfo, trays: List<Spool?>, select: ((Spool) -> Unit)? = null) {
    val tools = p.printTools
    val active = tools.singleOrNull { it.mounted }
    Row(verticalAlignment = Alignment.CenterVertically) {
        T("AMS 3H", 16.sp, weight = FontWeight.Bold)
        Spacer(Modifier.weight(1f))
        active?.let { T("Tool ${it.number} mounted", 13.sp, C.Accent, FontWeight.Medium) }
    }
    Gap(12.dp)
    for (rear in listOf(true, false)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (rear) Spacer(Modifier.weight(0.47f))
            for (number in (if (rear) 2..8 else 1..9) step 2) {
                val stored = trays.getOrNull(number - 1)
                val bypass = if (stored?.empty == true && tools.any { it.number == number && it.external && it.source?.ushr(8) == 256 - number })
                    p.externalSpool(256 - number) else null
                val spool = bypass ?: stored
                val selected = spool?.active == true
                val shape = RoundedCornerShape(10.dp)
                val action = if (select != null && spool != null) Modifier.clickable { select(spool) } else Modifier
                Column(Modifier.weight(1f).background(if (selected) C.AccentBg else C.Fill, shape)
                    .then(if (selected) Modifier.border(1.5.dp, C.Accent, shape) else Modifier)
                    .then(action).padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    T(if (bypass == null) "$number" else "$number Ext", 12.sp, if (selected) C.Accent else C.Text, FontWeight.Bold)
                    Gap(4.dp)
                    val loaded = spool?.known == true
                    val outline = Color(0xFF858585)
                    Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) {
                        if (loaded) {
                            Box(Modifier.fillMaxSize().background(Color(spool.color), CircleShape).border(1.dp, outline, CircleShape))
                            Box(Modifier.size(10.dp).background(C.Card, CircleShape).border(1.dp, outline, CircleShape))
                        } else {
                            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                                drawCircle(outline, radius = size.minDimension / 2 - 1.dp.toPx(),
                                    style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx(),
                                        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))))
                            }
                            T(if (spool?.empty == true) "–" else "?", 14.sp, secondary)
                        }
                    }
                    Gap(4.dp)
                    val material = when {
                        spool == null -> "?"
                        spool.empty -> "Empty"
                        else -> spool.type.ifBlank { "?" }
                    }
                    T(material, 11.sp, C.Text, FontWeight.Medium, maxLines = 1)
                }
            }
            if (rear) Spacer(Modifier.weight(0.47f))
        }
        Gap(6.dp)
    }
    val zones = p.rackZones(a)
    if (zones.isNotEmpty()) {
        Gap(6.dp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            zones.forEach { z ->
                Column(Modifier.weight(1f)) {
                    val timer = when (z.minutes) { null -> ""; 0 -> " · Idle"; else -> " · ${z.minutes} min left" }
                    T(if (z.dryer) "Dryer (${z.slots.joinToString(", ")})$timer" else "Storage", 12.sp, secondary)
                    Gap(2.dp)
                    val metrics = listOfNotNull(z.humidity?.let { "$it% RH" }, z.temperature?.let { "$it°C" })
                    T(metrics.joinToString("  ·  ").ifEmpty { "Unknown" }, 14.sp, weight = FontWeight.Medium)
                }
            }
        }
    }
}

@Composable
internal fun ToolTable(p: Printer) {
    val tools = p.printTools
    if (tools.isEmpty()) return
    val rack = p.ams.firstOrNull { it.first.model == "AMS 3H" }?.second
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            T("PrintTools", 16.sp, weight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            T("Hotend temperature", 12.sp, secondary)
        }
        Gap(8.dp)
        tools.forEach { tool ->
            val text = if (tool.mounted) C.Accent else C.Text
            val spool = when {
                tool.external -> p.externalSpool(tool.source!! ushr 8)
                tool.source?.ushr(8) == 32 -> rack?.getOrNull(tool.source and 255)
                else -> null
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(26.dp).background(if (tool.mounted) C.Accent else C.Fill, CircleShape), contentAlignment = Alignment.Center) {
                    T("${tool.number}", 13.sp, if (tool.mounted) C.OnAccent else C.Text, FontWeight.Bold)
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1.15f)) {
                    T(tool.input, 13.sp, text, FontWeight.Medium)
                    if (spool?.known == true) T(spool.name.removePrefix("Bambu "), 11.sp, secondary)
                    else if (tool.external) T("Not set", 11.sp, secondary)
                }
                Column(Modifier.weight(1f)) {
                    T(tool.diameter?.let { "$it mm" } ?: "Unknown", 13.sp)
                    tool.kind?.let { T(if (it == "TPU 2.85") "TPU 2.85 hotend" else it, 11.sp, secondary) }
                }
                val temp = tool.temperature?.let { "$it" + (tool.target?.let { t -> " / $t" } ?: "") + "°C" }
                T(temp ?: "—", 12.sp, text, modifier = Modifier.width(82.dp), align = androidx.compose.ui.text.style.TextAlign.End)
            }
        }
    }
    Gap(12.dp)
}
