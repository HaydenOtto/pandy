// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.ui.*

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gccammelli.pandy.studio.layers.Adaptive
import io.github.gccammelli.pandy.studio.layers.HeightRange
import io.github.gccammelli.pandy.studio.layers.LayerHeights
import io.github.gccammelli.pandy.studio.layers.LayerPlanner
import io.github.gccammelli.pandy.studio.studio.PlateObject
import io.github.gccammelli.pandy.studio.studio.Studio

/** What an object's layer heights are, in a word or two (the object panel's button). */
fun layersLabel(l: LayerHeights) = when {
    l.adaptive != null -> "Adaptive"
    l.imported != null -> "From file"
    l.ranges.isNotEmpty() -> "${l.ranges.size} range${if (l.ranges.size == 1) "" else "s"}"
    else -> "Uniform"
}

private fun mm(v: Double) = LayerPlanner.formatNumber(kotlin.math.round(v * 1000) / 1000).removeSuffix(".0")

/**
 * One object's layer heights, as Bambu Studio's and OrcaSlicer's variable layer height tool and height range modifiers
 * set them: uniform or adaptive (quality, smoothing), ranges of a fixed height, and the resulting layers drawn up the
 * object's height.
 */
@Composable
fun LayersSheet(studio: Studio, o: PlateObject, onDismiss: () -> Unit) = Sheet(onDismiss, "Layer heights · ${o.name}", confirm = null) {
    val layers = o.layers
    val plan = remember(studio.scene.version, layers, studio.overrides.toMap(), studio.printer, studio.process, studio.filaments.size) {
        runCatching { studio.layerPlan() }.getOrNull()
    }
    val mine = plan?.objects?.getOrNull(studio.scene.objects.indexOf(o))
    val limits = studio.layerLimits()
    Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
        Segmented(listOf("Uniform", "Adaptive"), if (layers.adaptive != null) 1 else 0, Modifier.fillMaxWidth().testTag("layers-mode")) { i ->
            studio.setLayers(o.id, if (i == 1) layers.copy(adaptive = layers.adaptive ?: Adaptive(), imported = null) else layers.copy(adaptive = null))
        }
        Gap(10.dp)
        val a = layers.adaptive
        if (a != null) {
            var quality by remember(a) { mutableFloatStateOf(a.quality.toFloat()) }
            var smoothing by remember(a) { mutableFloatStateOf(a.smoothing.toFloat()) }
            SliderRow("Quality", quality, 0f..1f, 0, if (quality < 0.34f) "Faster" else if (quality < 0.67f) "Balanced" else "Finer", { quality = it }) {
                studio.setLayers(o.id, layers.copy(adaptive = a.copy(quality = (kotlin.math.round(quality * 100) / 100.0))))
            }
            SliderRow("Smoothing", smoothing, 0f..Adaptive.MAX_SMOOTHING.toFloat(), Adaptive.MAX_SMOOTHING - 1, if (smoothing < 0.5f) "Off" else "${smoothing.toInt()} layers", { smoothing = it }) {
                studio.setLayers(o.id, layers.copy(adaptive = a.copy(smoothing = kotlin.math.round(smoothing).toInt())))
            }
            if (a.smoothing > 0) ToggleRow("Keep the finest layers", a.keepMin, subtitle = "Smoothing never thickens them") { studio.setLayers(o.id, layers.copy(adaptive = a.copy(keepMin = it))) }
            T("Thin layers where the surface is close to flat, thick ones on upright walls.", 13.sp, C.Sub, lh = 18.sp)
        } else if (layers.imported != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                T("The layer heights saved in the file.", 14.sp, C.Sub, modifier = Modifier.weight(1f))
                T("Clear", 14.sp, C.Accent, FontWeight.Medium, Modifier.clickable { studio.setLayers(o.id, layers.copy(imported = null)) }.padding(8.dp))
            }
        } else T("Every layer ${studio.value("layer_height")?.first ?: ""} mm, the process's height, apart from the ranges below.", 13.sp, C.Sub, lh = 18.sp)

        Gap(14.dp)
        if (mine != null && limits != null) {
            LayerChart(mine.plan.heights, mine.plan.tops, limits.min, limits.max)
            Gap(6.dp)
            T("${mine.plan.count} layers · ${mm(mine.plan.thinnest)}–${mm(mine.plan.thickest)} mm · printer allows ${mm(limits.min)}–${mm(limits.max)} mm", 13.sp, C.Sub,
                modifier = Modifier.testTag("layers-summary"))
        }
        plan?.notes?.filter { n -> !n.contains(":") || n.startsWith("${o.name}:") || plan.objects.none { n.startsWith("${it.name}:") } }?.forEach { Gap(6.dp); T(it, 13.sp, C.Sub, lh = 18.sp) }
        val names = studio.scene.objects.map { it.name }
        fun about(text: String, name: String) = text.startsWith("$name:") || text.startsWith("$name is ")
        plan?.errors?.filter { e -> about(e, o.name) || names.none { about(e, it) } }?.forEach {
            Gap(6.dp); T(it, 13.sp, C.Red, lh = 18.sp, modifier = Modifier.testTag("layers-error"))
        }

        Gap(16.dp)
        T("Height ranges", 15.sp, weight = FontWeight.Medium)
        T("Layers of a set height between two heights, above everything else.", 13.sp, C.Sub, lh = 18.sp)
        layers.ranges.forEachIndexed { i, r ->
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                T("${mm(r.from)}–${mm(r.to)} mm", 15.sp, modifier = Modifier.weight(1f))
                T("${mm(r.height)} mm layers", 15.sp, C.Sub)
                Spacer(Modifier.width(12.dp))
                Icon(Icons.Default.Close, "Remove range", Modifier.size(22.dp).clickable { studio.setLayers(o.id, layers.copy(ranges = layers.ranges.filterIndexed { j, _ -> j != i })) }, tint = C.Sub)
            }
        }
        RangeEditor(o.worldBounds().size.z.toDouble(), limits?.let { it.min to it.max }, studio.value("layer_height")?.first?.toDoubleOrNull() ?: 0.2) { r ->
            studio.setLayers(o.id, layers.copy(ranges = (layers.ranges + r).sortedBy { it.from }))
        }

        Gap(16.dp)
        if (studio.scene.objects.size > 1) T("Use these on every object of the plate", 15.sp, C.Accent, FontWeight.Medium, Modifier.clickable { studio.shareLayers(o.id) }.padding(vertical = 10.dp))
        if (!layers.isUniform) T("Reset to uniform layers", 15.sp, C.Red, FontWeight.Medium, Modifier.clickable { studio.setLayers(o.id, LayerHeights.UNIFORM) }.padding(vertical = 10.dp).testTag("layers-reset"))
        Gap(12.dp)
    }
}

@Composable
private fun SliderRow(label: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int, valueText: String, onChange: (Float) -> Unit, onDone: () -> Unit) =
    Row(verticalAlignment = Alignment.CenterVertically) {
        T(label, 14.sp, C.Sub, modifier = Modifier.width(84.dp))
        Slider(value, onChange, Modifier.weight(1f), valueRange = range, steps = steps, onValueChangeFinished = onDone,
            colors = SliderDefaults.colors(thumbColor = C.Accent, activeTrackColor = C.Accent, inactiveTrackColor = C.Track))
        T(valueText, 13.sp, modifier = Modifier.width(76.dp).padding(start = 8.dp))
    }

/** The layers drawn from the bed (left) to the top (right): bar height is layer thickness between the printer's limits. */
@Composable
private fun LayerChart(heights: DoubleArray, tops: DoubleArray, min: Double, max: Double) {
    val accent = C.Accent; val line = C.Line; val sub = C.Sub
    Canvas(Modifier.fillMaxWidth().height(96.dp).clip(RoundedCornerShape(10.dp)).background(C.Fill).testTag("layers-chart")) {
        val top = tops.lastOrNull() ?: return@Canvas
        if (top <= 0) return@Canvas
        val span = (max - min).takeIf { it > 1e-9 } ?: 1.0
        fun y(h: Double) = size.height - 8f - ((h - min) / span).toFloat().coerceIn(0f, 1f) * (size.height - 16f)
        drawLine(line, Offset(0f, y(max)), Offset(size.width, y(max)), 1f)
        drawLine(line, Offset(0f, y(min)), Offset(size.width, y(min)), 1f)
        // A step line: each layer flat across its own height, a riser where the next one changes.
        var z = 0.0
        for (i in heights.indices) {
            val x0 = (z / top).toFloat() * size.width; z = tops[i]; val x1 = (z / top).toFloat() * size.width
            if (i > 1) drawLine(accent, Offset(x0, y(heights[i - 1])), Offset(x0, y(heights[i])), 2f)
            drawLine(if (i == 0) sub else accent, Offset(x0, y(heights[i])), Offset(x1, y(heights[i])), 3f)
        }
    }
}

/** Adds a range: from, to (mm above the object's bottom) and its layer height, checked against the printer. */
@Composable
private fun RangeEditor(objectHeight: Double, limits: Pair<Double, Double>?, defaultHeight: Double, onAdd: (HeightRange) -> Unit) {
    var open by remember { mutableStateOf(false) }
    if (!open) { T("Add a range", 15.sp, C.Accent, FontWeight.Medium, Modifier.clickable { open = true }.padding(vertical = 10.dp).testTag("layers-add-range")); return }
    var from by remember { mutableStateOf("0") }
    var to by remember { mutableStateOf(mm(objectHeight)) }
    var height by remember { mutableStateOf(mm(limits?.first ?: defaultHeight)) }
    val f = from.toDoubleOrNull(); val t = to.toDoubleOrNull(); val h = height.toDoubleOrNull()
    val error = when {
        f == null || t == null || h == null -> "Enter numbers"
        f < 0 || t <= f -> "\"To\" must be above \"from\""
        limits != null && (h < limits.first - 1e-9 || h > limits.second + 1e-9) -> "Layers of ${mm(limits.first)}–${mm(limits.second)} mm on this printer"
        f >= objectHeight -> "The object is ${mm(objectHeight)} mm tall"
        else -> null
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumberField("From mm", "range-from", from, Modifier.weight(1f)) { from = it }
        NumberField("To mm", "range-to", to, Modifier.weight(1f)) { to = it }
        NumberField("Layer mm", "range-height", height, Modifier.weight(1f)) { height = it }
    }
    Gap(4.dp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        T(error ?: "", 12.sp, C.Red, modifier = Modifier.weight(1f))
        T("Cancel", 15.sp, C.Sub, modifier = Modifier.clickable { open = false }.padding(10.dp))
        T("Add", 15.sp, if (error == null) C.Accent else C.Faint, FontWeight.Medium, Modifier.clickable(enabled = error == null) { onAdd(HeightRange(f!!, t!!, h!!)); open = false }.padding(10.dp).testTag("range-add"))
    }
}

@Composable
private fun NumberField(label: String, tag: String, value: String, modifier: Modifier, onChange: (String) -> Unit) = Column(modifier) {
    T(label, 12.sp, C.Sub)
    Box(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(10.dp)).background(C.Fill).padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
        BasicTextField(value, onChange, singleLine = true, textStyle = TextStyle(fontSize = 16.sp, color = C.Text), cursorBrush = SolidColor(C.Accent),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth().testTag(tag))
    }
}
