// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy

/** The slicer's name (`nozzle_volume_type`) for a standard-flow nozzle. */
const val STANDARD_FLOW = "Standard"

/**
 * The slicer's flow type (`nozzle_volume_type`: "Standard", "High Flow", "TPU High Flow", "E3D High Flow") for a nozzle
 * type sensor's state, or null when it doesn't say. The states are the Bambu Lab integration's ("hardened_steel",
 * "high_flow_hardened_steel", "tpu_high_flow"), and Pandy's own "e3d_high_flow_…" (see [nozzleTypeName]). The
 * integration names an E3D nozzle like a standard one, so Pandy can only tell them apart in its direct LAN mode.
 */
fun nozzleFlowType(sensor: String?): String? {
    // The integration passes a single-nozzle printer's raw code ("HH01") through unnamed.
    val name = sensor?.let(::nozzleTypeName) ?: return null
    return when {
        name.startsWith("tpu_high_flow") -> "TPU High Flow"
        name.startsWith("e3d_high_flow_") -> "E3D High Flow"
        name.startsWith("high_flow_") -> "High Flow"
        name in STANDARD_NOZZLES -> STANDARD_FLOW
        else -> null
    }
}

private val STANDARD_NOZZLES = setOf("stainless_steel", "hardened_steel", "tungsten_carbide", "brass")

/**
 * The flow type of each of the printer's nozzles as the slicer's extruders list them (left first, as its
 * `nozzle_volume_type`), or null when the printer hasn't said (or Pandy doesn't slice for its nozzles: the H2C's
 * nozzle rack). Like Bambu Studio's "sync extruders", a 0.2 mm nozzle and the X1E are always Standard.
 */
fun nozzleVolumeTypes(p: Printer): List<String>? = nozzleFlows(p)?.takeIf { null !in it }?.filterNotNull()

/** [nozzleVolumeTypes] side by side, null for a nozzle that hasn't said; null for a printer Pandy doesn't slice for (H2C). */
fun nozzleFlows(p: Printer): List<String?>? {
    val model = p.model.uppercase()
    if (model.startsWith("H2C")) return null
    if (model.startsWith("X1E")) return listOf(STANDARD_FLOW)
    // A 0.2 mm nozzle is sliced as Standard whatever its type: without its size only a Standard type is known.
    fun flow(type: String?, diameter: String?): String? = when (diameter?.toDoubleOrNull()) {
        null -> nozzleFlowType(type)?.takeIf { it == STANDARD_FLOW }
        0.2 -> STANDARD_FLOW
        else -> nozzleFlowType(type)
    }
    if (!isDualNozzleModel(p.model)) return listOf(flow(p.state("sensor.nozzle_type"), p.state("sensor.nozzle_diameter")))
    val diameter = p.state("sensor.nozzle_diameter")
    return listOf("left", "right").map { side -> flow(p.state("sensor.${side}_nozzle_type"), p.state("sensor.${side}_nozzle_diameter") ?: diameter) }
}

/** [nozzleFlowLabel], "Standard" for standard nozzles only. */
fun nozzleFlowName(types: List<String>?): String = nozzleFlowLabel(types) ?: STANDARD_FLOW

/**
 * "High Flow", or "High Flow left, Standard right" when the nozzles differ; null for standard nozzles only. [short]
 * names them as Bambu's nozzle labels do ("HF", "TPU HF"), and leaves out a standard nozzle ("HF left").
 */
fun nozzleFlowLabel(types: List<String>?, short: Boolean = false): String? {
    if (types == null || types.all { it == STANDARD_FLOW }) return null
    fun name(t: String) = if (short) t.replace("High Flow", "HF") else t
    if (types.size == 2 && types[0] != types[1]) {
        val sides = listOf("left", "right").zip(types).filter { !short || it.second != STANDARD_FLOW }
        return sides.joinToString(", ") { (side, t) -> "${name(t)} $side" }
    }
    return name(types[0])
}
