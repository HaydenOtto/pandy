// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.model.P2
import io.github.gccammelli.pandy.studio.model.Planar
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min

/**
 * How much room a printer's toolhead needs when it prints one object after another ("by object"), as Bambu Studio's
 * machine presets give it, in millimetres:
 * - [radius]: around the nozzle, the toolhead's reach (extruder_clearance_max_radius);
 * - [heightToRod]: from the nozzle tip up to the gantry rod, which spans the whole bed width (extruder_clearance_height_to_rod);
 * - [heightToLid]: from the nozzle tip up to the top of the toolhead (extruder_clearance_height_to_lid);
 * - [distToRod]: from the nozzle across to the rod's far edge, in Y (extruder_clearance_dist_to_rod);
 * - [nozzleHeight]: how far the bare nozzle sticks out below the rest of the toolhead (nozzle_height);
 * - [printableHeight]: the tallest object the printer can print.
 */
data class Clearance(
    val radius: Double, val heightToRod: Double, val heightToLid: Double, val distToRod: Double,
    val nozzleHeight: Double, val printableHeight: Double,
) {
    /** Each value at its safer end of the two: more room around the nozzle and lower limits. */
    fun safer(other: Clearance) = Clearance(
        max(radius, other.radius), min(heightToRod, other.heightToRod), min(heightToLid, other.heightToLid),
        max(distToRod, other.distToRod), min(nozzleHeight, other.nozzleHeight), min(printableHeight, other.printableHeight),
    )

    companion object {
        /** Bambu Studio's MAX_OUTER_NOZZLE_RADIUS: the bare nozzle's widest point, all that passes beside objects lower than it. */
        const val NOZZLE_RADIUS = 4.0

        /**
         * Bambu Studio 2.8's own machine presets (every nozzle size gives the same values), by printer_model. A sliced
         * file or project may carry other values; checks use the safer of the two, so a project cannot shrink them.
         */
        val KNOWN: Map<String, Clearance> = mapOf(
            "Bambu Lab X1 Carbon" to Clearance(68.0, 34.0, 90.0, 33.0, 4.2, 250.0),
            "Bambu Lab X1" to Clearance(68.0, 34.0, 90.0, 33.0, 4.2, 250.0),
            "Bambu Lab X1E" to Clearance(68.0, 34.0, 90.0, 33.0, 4.2, 250.0),
            "Bambu Lab P1S" to Clearance(68.0, 34.0, 90.0, 33.0, 4.2, 250.0),
            "Bambu Lab P1P" to Clearance(68.0, 34.0, 90.0, 33.0, 4.2, 250.0),
            "Bambu Lab P2S" to Clearance(72.0, 32.5, 141.5, 36.5, 4.2, 256.0),
            "Bambu Lab A1" to Clearance(73.0, 25.0, 256.0, 56.5, 4.76, 256.0),
            "Bambu Lab A1 mini" to Clearance(73.0, 25.0, 180.0, 56.5, 4.76, 180.0),
            "Bambu Lab A2L" to Clearance(73.0, 25.0, 325.0, 56.5, 4.76, 325.0),
            "Bambu Lab H2D" to Clearance(96.0, 47.4, 201.0, 50.0, 4.0, 325.0),
            "Bambu Lab H2D Pro" to Clearance(96.0, 47.4, 201.0, 50.0, 4.0, 325.0),
            "Bambu Lab H2C" to Clearance(96.0, 47.4, 201.0, 50.0, 4.0, 325.0),
            "Bambu Lab H2S" to Clearance(81.0, 33.0, 187.0, 56.0, 4.0, 340.0),
            "Bambu Lab X2D" to Clearance(60.0, 32.8, 133.0, 33.0, 4.0, 261.0),
        )

        /** For a printer not in [KNOWN]: the widest reach and lowest limits of them all. */
        val CAUTIOUS = KNOWN.values.reduce { a, b -> a.safer(b) }

        /**
         * The clearance to check with: the printer's known values made no less safe by [values] (a preset's or a sliced
         * file's own, by option name), or [CAUTIOUS] made so for a printer Pandy does not know.
         */
        fun of(printerModel: String?, values: (String) -> String?): Clearance {
            val base = KNOWN[printerModel?.trim()] ?: CAUTIOUS
            fun v(key: String) = values(key)?.split(',', ';')?.firstOrNull()?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
            val declared = Clearance(
                // OrcaSlicer writes the reach as extruder_clearance_radius; Bambu Studio's of that name is a smaller,
                // inner figure, so the wider of the two counts.
                listOfNotNull(v("extruder_clearance_max_radius"), v("extruder_clearance_radius")).maxOrNull() ?: base.radius, v("extruder_clearance_height_to_rod") ?: base.heightToRod,
                v("extruder_clearance_height_to_lid") ?: base.heightToLid, v("extruder_clearance_dist_to_rod") ?: base.distToRod,
                v("nozzle_height") ?: base.nozzleHeight, v("printable_height") ?: base.printableHeight,
            )
            return base.safer(declared)
        }
    }
}

/** An object on the plate as the by-object check sees it: its convex outline on the bed and its height. */
data class Footprint(val name: String, val hull: List<P2>, val height: Double)

/** Why a plate can't be printed one object after another. [objects] are indices into the checked list. */
sealed class SequenceProblem(val objects: List<Int>) {
    abstract fun message(names: List<String>): String

    /** Two objects are closer than the toolhead needs. */
    class TooClose(val a: Int, val b: Int, private val distance: Double, val needed: Double) : SequenceProblem(listOf(a, b)) {
        override fun message(names: List<String>) =
            "${names[a]} and ${names[b]} are ${mm(distance)} apart; printing one after the other needs ${mm(needed)}, or the toolhead hits the first."
    }

    /** An object printed before another is taller than the gantry or the toolhead allows. */
    class TooTall(val index: Int, private val height: Double, val limit: Double, private val reason: String) : SequenceProblem(listOf(index)) {
        override fun message(names: List<String>) = "${names[index]} is ${mm(height)} tall; $reason allows ${mm(limit)}."
    }

    companion object {
        fun mm(v: Double) = ((v * 10).let { kotlin.math.round(it) } / 10).let { if (it == kotlin.math.floor(it)) "${it.toLong()} mm" else "$it mm" }
    }
}

/**
 * Bambu Studio's own by-object check (Print::sequential_print_clearance_valid), done before slicing so Studio can show
 * which objects conflict. Objects print in the order given (Bambu Studio's object list order):
 * - every two objects' outlines stay apart by the toolhead's reach plus any skirt round each object; when every
 *   object is lower than the bare nozzle, only the nozzle's own width. Unlike Bambu Studio, the brim counts too: the
 *   nozzle draws it that much nearer the objects already printed;
 * - each object but the last is no taller than the toolhead ([Clearance.heightToLid]), and no taller than the gantry
 *   rod ([Clearance.heightToRod]) when an object printed after it is level with it in Y: the rod sweeps over it while
 *   that object prints. Level means within [rodReach]: the wider of Bambu Studio's [Clearance.distToRod] and
 *   OrcaSlicer's half the toolhead's reach, so a plate that passes here passes both engines' checks.
 * The engine checks the same again and refuses the plate, and Pandy checks the sliced G-code itself ([SequenceGcode]).
 */
object SequentialPlate {
    /** What Bambu Studio leaves between outlines it lets through: 0.1 mm off each side's half. */
    const val SLACK = 0.2

    /** How far apart in Y two objects count as level, for the rod: the wider of Bambu Studio's and OrcaSlicer's. */
    fun rodReach(c: Clearance) = max(c.distToRod, c.radius / 2)

    fun check(objects: List<Footprint>, c: Clearance, skirt: Double = 0.0, brim: Double = 0.0, rodReach: Double = rodReach(c)): List<SequenceProblem> {
        if (objects.size < 2) return emptyList()
        val allShort = objects.all { it.height < c.nozzleHeight }
        var side = 0.5 * (if (allShort) Clearance.NOZZLE_RADIUS else c.radius) - SLACK / 2
        if (skirt > 0.0) side = max(side + 0.5 * skirt, skirt)
        val needed = 2 * side + max(brim, 0.0)
        val out = mutableListOf<SequenceProblem>()
        for (i in objects.indices) for (j in i + 1 until objects.size) {
            val d = Planar.hullHull(objects[i].hull, objects[j].hull)
            if (d < needed) out += SequenceProblem.TooClose(i, j, d, needed)
        }
        for (k in objects.indices) {
            val o = objects[k]
            if (o.hull.isEmpty()) continue
            if (k == objects.lastIndex) {
                if (o.height > c.printableHeight) out += SequenceProblem.TooTall(k, o.height, c.printableHeight, "the printer")
                continue
            }
            val y = Planar.yRange(o.hull)
            val under = (k + 1 until objects.size).firstOrNull { i ->
                objects[i].hull.isNotEmpty() && Planar.yRange(objects[i].hull).let { yi ->
                    // The later object's brim and skirt reach out in Y too, and the nozzle draws them under the rod.
                    min(y.endInclusive, yi.endInclusive) + rodReach + max(brim, 0.0) + max(skirt, 0.0) - max(y.start, yi.start) > 0.0
                }
            }
            if (under != null && o.height > c.heightToRod)
                out += SequenceProblem.TooTall(k, o.height, c.heightToRod, "the gantry rod, which passes over it while ${objects[under].name} prints,")
            else if (o.height > c.heightToLid)
                out += SequenceProblem.TooTall(k, o.height, c.heightToLid, "the toolhead, for an object printed before others,")
        }
        return out
    }

    /**
     * Bambu Studio's own values for the skirt and brim options a preset leaves out (PrintConfig.cpp): Bambu's profiles
     * set most of them, but not brim_type, whose default is an automatic brim.
     */
    val ENGINE_DEFAULTS = mapOf(
        "brim_type" to "auto_brim", "brim_width" to "0", "brim_object_gap" to "0",
        "skirt_loops" to "1", "skirt_per_object" to "1", "skirt_height" to "1", "skirt_distance" to "2", "draft_shield" to "disabled",
    )

    /** How far a brim reaches out from each object (any brim but none; an automatic one at its widest). */
    fun brimReach(values: (String) -> String?): Double {
        val type = values("brim_type")?.trim() ?: return 0.0
        if (type == "no_brim" || type.isEmpty()) return 0.0
        fun num(key: String) = values(key)?.split(',')?.firstOrNull()?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: 0.0
        return num("brim_width") + num("brim_object_gap")
    }

    /**
     * How far the skirt round each object reaches out (Bambu Studio's get_real_skirt_dist): only a skirt drawn per
     * object counts, from the process settings by option name.
     */
    fun skirtReach(values: (String) -> String?): Double {
        fun num(key: String) = values(key)?.split(',')?.firstOrNull()?.trim()?.toDoubleOrNull()
        // Bambu Studio: skirt_per_object; OrcaSlicer: skirt_type perobject (a combined skirt goes round them all, first).
        val perObject = values("skirt_type")?.trim()?.let { it == "perobject" } ?: (values("skirt_per_object")?.trim() == "1")
        if (!perObject) return 0.0
        val shield = values("draft_shield")?.trim().let { it != null && it != "disabled" && it != "0" }
        var loops = num("skirt_loops")?.toInt() ?: 0
        val hasSkirt = ((num("skirt_height") ?: 0.0) > 0 && loops > 0) || shield
        if (!hasSkirt) return 0.0
        if (shield && loops == 0) loops = 1
        if (loops <= 0) return 0.0
        val distance = num("skirt_distance") ?: 0.0
        val nozzle = num("nozzle_diameter") ?: 0.4
        val height = num("initial_layer_print_height") ?: 0.2
        fun width(key: String) = values(key)?.split(',')?.firstOrNull()?.trim()?.let { w ->
            if (w.endsWith("%")) w.removeSuffix("%").toDoubleOrNull()?.let { it / 100 * nozzle } else w.toDoubleOrNull()
        }?.takeIf { it > 0 }
        val width = width("initial_layer_line_width") ?: width("line_width") ?: (nozzle * 1.125)
        val spacing = width - height * (1 - PI / 4)
        return distance + (loops - 0.5) * spacing + 0.5 * width
    }
}
