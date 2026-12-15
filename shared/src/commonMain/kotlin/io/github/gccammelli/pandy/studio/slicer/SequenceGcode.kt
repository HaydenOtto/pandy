// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.model.P2
import io.github.gccammelli.pandy.studio.model.Planar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Checks sliced G-code, on its own and without trusting the slicer, for moves that would drive the toolhead into what
 * it has already printed. It follows every move and keeps, per object (Bambu's "start printing object" labels), the
 * outline of the material laid at each height on the plate. A move with the nozzle tip at height z must stay clear of
 * all material above z:
 * - by the bare nozzle's width ([Clearance.NOZZLE_RADIUS], less for material only just above the tip, as the nozzle
 *   tapers to its tip), for material up to [Clearance.nozzleHeight] above it;
 * - by the toolhead's reach ([Clearance.radius]) for material higher than that;
 * - in Y by [Clearance.distToRod] for material higher than the gantry rod ([Clearance.heightToRod]), which spans the
 *   whole bed;
 * - entirely, for material higher than the top of the toolhead ([Clearance.heightToLid]).
 * Commands the printer carries out with moves of its own (a tool change, homing, probing, and any command not known
 * to stay put) must find nothing above the nozzle anywhere.
 *
 * The printer's start sequence (up to the first object, or the first layer in a file without objects) is the printer
 * maker's: its moves are not checked, and its purge lines count only where they are taller than [PURGE_HEIGHT].
 *
 * Printing by layer passes trivially (nothing printed is ever above the nozzle); printing by object passes when the
 * objects are far enough apart, short enough and travelled between high enough. The clearance comes from the file's
 * own printer settings, made no less safe by Pandy's table of Bambu printers ([Clearance.of]).
 */
object SequenceGcode {
    /** Material up to this far above the nozzle tip is the layer it is printing (rounding of Z in the file). */
    const val LEVEL = 0.05
    /**
     * How much closer than the toolhead's reach (or the rod's) a move may come. Bambu Studio keeps objects' outlines
     * apart by the reach less 0.2 mm, but its own moves then stray outside an object's outline: the spiral lift at each
     * layer change circles up to about 2.5 mm out, and wipes follow the wall. Its reach figures are themselves wider
     * than the toolhead (an X1's is 68 mm, its toolhead 57 mm), which is what this allowance spends.
     */
    const val SLACK = 3.0
    /** The same for the bare nozzle, beside material lower than the rest of the toolhead. */
    const val NOZZLE_SLACK = 0.5
    /** Homing and probing touch the bed; before the print they meet nothing higher than a purge line. */
    const val PURGE_HEIGHT = 1.0
    /** The bucket for what the start sequence lays down. */
    private const val START = "start"
    /** Problems reported, at most; a file with one is refused anyway. */
    const val MAX_PROBLEMS = 5

    /**
     * The nozzle's taper: (height above the tip, radius there, allowance), up to its full width. Outlines are the
     * printed lines' centres; the full width, Bambu Studio's 4 mm, is already wider than a nozzle's cone, and both
     * engines place objects lower than the nozzle 4 mm apart less 0.2.
     */
    private val TAPER = listOf(Triple(LEVEL, 0.6, 0.05), Triple(0.25, 1.0, 0.05), Triple(0.5, 1.5, 0.1), Triple(1.0, 2.5, 0.25), Triple(1.75, Clearance.NOZZLE_RADIUS, NOZZLE_SLACK))

    /** Commands known to move nothing (settings, temperatures, fans, waits, the camera, labels, conditionals). */
    private val STAY = setOf(
        "G4", "G21", "G29.1", "G29.2", "G90", "G91", "G392",
        "M17", "M18", "M73", "M73.2", "M82", "M83", "M84", "M104", "M105", "M106", "M107", "M109", "M140", "M141", "M142",
        "M190", "M191", "M201", "M201.2", "M203", "M204", "M205", "M220", "M221", "M400", "M412", "M500", "M620", "M620.11",
        "M621", "M622.1", "M624", "M625", "M628", "M629", "M900", "M960", "M971", "M975", "M981", "M991",
        "M993", "M1002", "M1003", "M1004", "M1006", "M1007", "M211",
    )
    /** Commands that drive the nozzle down onto the bed. */
    private val TO_BED = setOf("G28", "G29", "G380")

    private class Bucket(val label: String) {
        private val layers = HashMap<Long, MutableList<P2>>()
        private val compacted = HashMap<Long, Int>()
        var maxTop = Double.NEGATIVE_INFINITY; private set
        /** Bounds of everything here, for a quick test of moves far away. */
        var minX = Double.POSITIVE_INFINITY; private set
        var maxX = Double.NEGATIVE_INFINITY; private set
        var minY = Double.POSITIVE_INFINITY; private set
        var maxY = Double.NEGATIVE_INFINITY; private set
        private var tops = DoubleArray(0)
        private var suffix: Array<List<P2>> = emptyArray()
        private var dirty = false

        fun add(top: Double, p: P2) {
            val key = kotlin.math.round(top * 1000).toLong()
            val list = layers.getOrPut(key) { ArrayList() }
            list.add(p)
            // Keep each layer to its outline as it grows: a layer's points are many, its outline a few dozen.
            if (list.size > (compacted[key] ?: 0) + 256) { val h = Planar.hull(list); list.clear(); list.addAll(h); compacted[key] = h.size }
            if (top > maxTop) maxTop = top
            minX = min(minX, p.x); maxX = max(maxX, p.x); minY = min(minY, p.y); maxY = max(maxY, p.y)
            dirty = true
        }

        /** The outline of everything here whose top is above [z]. */
        fun above(z: Double): List<P2> {
            if (dirty) {
                val keys = layers.keys.sorted()
                tops = DoubleArray(keys.size) { keys[it] / 1000.0 }
                val hulls = arrayOfNulls<List<P2>>(keys.size)
                var acc: List<P2> = emptyList()
                for (i in keys.indices.reversed()) { acc = Planar.hull(acc + layers.getValue(keys[i])); hulls[i] = acc }
                @Suppress("UNCHECKED_CAST")
                suffix = hulls as Array<List<P2>>
                dirty = false
            }
            var lo = 0; var hi = tops.size
            while (lo < hi) { val mid = (lo + hi) / 2; if (tops[mid] > z) hi = mid else lo = mid + 1 }
            return if (lo < tops.size) suffix[lo] else emptyList()
        }
    }

    /** The printer and plate settings the check needs, from the file's config block. */
    class Settings(val clearance: Clearance, val minX: Double, val minY: Double, val maxX: Double, val maxY: Double, val sequence: String?)

    fun settings(gcode: CharSequence): Settings {
        val values = config(gcode)
        val c = Clearance.of(printerModel(values)) { values[it] }
        // Any point that is not two finite numbers makes the whole area unknown: the plane is the plate then.
        val parts = values["printable_area"]?.split(',').orEmpty()
        val area = parts.map { p -> p.trim().split('x').takeIf { it.size == 2 }?.let { (a, b) -> a.toDoubleOrNull()?.let { x -> b.toDoubleOrNull()?.let { y -> P2(x, y) } } } }
            .takeIf { pts -> pts.all { it != null && it.x.isFinite() && it.y.isFinite() } }?.filterNotNull().orEmpty()
        return if (area.size >= 3) Settings(c, area.minOf { it.x }, area.minOf { it.y }, area.maxOf { it.x }, area.maxOf { it.y }, values["print_sequence"])
        else Settings(c, -1e9, -1e9, 1e9, 1e9, values["print_sequence"])
    }

    /**
     * The file's printer_model; a file sliced from a user preset may leave it blank, and then the system printer preset
     * it inherits from names it ("Bambu Lab X1 Carbon 0.4 nozzle", last in inherits_group).
     */
    fun printerModel(values: Map<String, String>): String? {
        values["printer_model"]?.trim()?.trim('"')?.takeIf { it.isNotEmpty() }?.let { return it }
        val machine = values["inherits_group"]?.split(';')?.lastOrNull()?.trim()?.trim('"') ?: return null
        return Regex("^(.*?) [0-9.]+ nozzle$").find(machine)?.groupValues?.get(1)?.takeIf { it in Clearance.KNOWN }
    }

    /** "; key = value" lines: the config block when there is one, otherwise the whole file. */
    fun config(gcode: CharSequence): Map<String, String> {
        val text = gcode.toString()
        val start = text.indexOf("; CONFIG_BLOCK_START").takeIf { it >= 0 } ?: 0
        val end = text.indexOf("; CONFIG_BLOCK_END", start).takeIf { it >= 0 } ?: text.length
        val out = HashMap<String, String>()
        var i = start
        while (i < end) {
            var e = text.indexOf('\n', i); if (e < 0 || e > end) e = end
            if (text.startsWith("; ", i)) {
                // Within this line only: a search to the end of the file for every comment would be quadratic.
                val eq = text.substring(i, e).indexOf(" = ").let { if (it < 0) -1 else i + it }
                if (eq in (i + 2) until e) out.putIfAbsent(text.substring(i + 2, eq).trim(), text.substring(eq + 3, e).trim())
            }
            i = e + 1
        }
        return out
    }

    /**
     * What is wrong with [gcode]. A file with none of the markers that end the start sequence (an object label or a
     * layer change) is checked from its first line instead.
     */
    fun problems(gcode: CharSequence, settings: Settings = settings(gcode)): List<String> {
        val w = Walker(settings)
        val out = w.run(gcode)
        return if (w.started) out else Walker(settings, fromTheTop = true).run(gcode)
    }

    private class Walker(private val s: Settings, fromTheTop: Boolean = false) {
        private val c = s.clearance
        private val buckets = LinkedHashMap<String, Bucket>()
        private val order = ArrayList<String>()
        private var top = Double.NEGATIVE_INFINITY
        private val out = ArrayList<String>()
        private val seen = HashSet<String>()
        private var x = 0.0; private var y = 0.0; private var z = 0.0; private var e = 0.0
        /** Whether each axis's position is known: not at the start, nor after homing, until a move names it. */
        private var kx = false; private var ky = false; private var kz = false
        private var absolute = true; private var eAbsolute = true
        private var label = ""
        /** Whether the print proper has begun: the start sequence is over (or the file has no markers of it). */
        private var printing = fromTheTop
        /** Whether a marker of the print's start was seen. */
        var started = false; private set
        private var lineNo = 0

        fun bucket(l: String) = buckets.getOrPut(l) { if (l != START) order.add(l); Bucket(l) }

        fun name(l: String): String = if (l == START) "the purge line" else if (l.isEmpty()) "material outside any object (a skirt or prime tower)"
            else "the ${ordinal(order.indexOf(l) + 1)} object printed"

        fun report(kind: String, l: String, text: String) {
            if (out.size >= MAX_PROBLEMS || !seen.add("$kind/$l")) return
            out += "Line $lineNo: $text"
        }

        fun run(gcode: CharSequence): List<String> {
            var start = 0
            val n = gcode.length
            while (start < n && out.size < MAX_PROBLEMS) {
                var end = start; while (end < n && gcode[end] != '\n') end++
                lineNo++
                line(gcode, start, end)
                start = end + 1
            }
            return out
        }

        private val word = StringBuilder()
        private val args = HashMap<Char, Double>()
        /** The plane arcs turn in: G17 (XY) is the only one Bambu printers use. */
        private var xyPlane = true
        /**
         * Inside M622 J… … M623: a block the printer runs or skips as it decides at print time (the time-lapse's move
         * to the chute, calibrations). Moves in it may not happen, so afterwards where the head is is not known: in
         * X and Y if the block moved it there, and in Z at the lower of before and after if it moved in Z.
         */
        private var depth = 0; private var blockXY = false; private var blockZ = false; private var preZ = 0.0
        /** The modes when the block began: a block that leaves them changed, if skipped, leaves them unknown. */
        private var preModes = Triple(true, true, true)
        /** Whether E changed inside the block: if the printer skipped it, the extruder's coordinate is not known. */
        private var blockE = false
        /** Whether the extruder's coordinate is known; until a G92 E outside any block says it, every absolute E counts. */
        private var eKnown = true

        fun line(t: CharSequence, from: Int, to: Int) {
            var semi = to
            for (i in from until to) if (t[i] == ';') { semi = i; break }
            // A checksum ("*71") ends the command: what follows it is not part of it.
            var code = semi
            for (i in from until semi) if (t[i] == '*') { code = i; break }
            if (semi < to) comment(t.subSequence(semi + 1, to).toString().trim())
            var i = from
            while (i < code && t[i].isWhitespace()) i++
            if (i >= code) return
            word.setLength(0)
            while (i < code && !t[i].isWhitespace()) { word.append(t[i]); i++ }
            // A line number ("N120 G1 X5*71") goes, with its checksum: the command follows it.
            if (word.length > 1 && word[0].uppercaseChar() == 'N' && word.substring(1).all { it.isDigit() }) {
                while (i < code && t[i].isWhitespace()) i++
                word.setLength(0)
                while (i < code && !t[i].isWhitespace()) { word.append(t[i]); i++ }
                if (word.isEmpty()) return
            }
            val cmd = canonical(word.toString().uppercase())
            args.clear()
            while (i < code) {
                while (i < code && t[i].isWhitespace()) i++
                if (i >= code) break
                val letter = t[i].uppercaseChar(); i++
                val s0 = i
                while (i < code && !t[i].isWhitespace()) i++
                if (letter.isLetter()) t.subSequence(s0, i).toString().substringBefore('*').toDoubleOrNull()?.let { args[letter] = it } ?: run { if (s0 == i) args[letter] = Double.NaN }
            }
            command(cmd, args)
        }

        /** "G01" is "G1", "M620.10" stays as it is: leading zeros of the number go. */
        fun canonical(w: String): String {
            if (w.length < 3 || (w[0] != 'G' && w[0] != 'M') || w[1] != '0') return w
            val digits = w.drop(1).trimStart('0')
            return w[0] + (if (digits.isEmpty() || digits[0] == '.') "0$digits" else digits)
        }

        fun comment(text: String) {
            when {
                text.startsWith("start printing object, unique label id:") -> { label = text.substringAfter(':').trim(); printing = true; started = true }
                // Bambu Studio's layer marker, and OrcaSlicer's for other printers.
                text == "CHANGE_LAYER" || text == "LAYER_CHANGE" -> { printing = true; started = true }
                text.startsWith("stop printing object") -> label = ""
            }
        }

        fun command(cmd: String, a: Map<Char, Double>) {
            when {
                cmd == "G0" || cmd == "G1" -> move(a, arc = 0)
                cmd == "G2" || cmd == "G3" -> if (xyPlane) move(a, arc = if (cmd == "G2") -1 else 1) else {
                    // An arc in XZ or YZ: not followed. Refused once something is printed; its path is not known.
                    if (printing && top > LEVEL) report("plane", "", "$cmd turns an arc outside the XY plane, which Pandy does not follow.")
                    anywhere(cmd); kx = false; ky = false; kz = false
                }
                cmd == "G17" -> xyPlane = true
                cmd == "G18" || cmd == "G19" -> xyPlane = false
                cmd == "G20" -> report("inch", "", "G20 switches to inches; Pandy checks files in millimetres only.")
                cmd == "G90" -> absolute = true
                cmd == "G91" -> absolute = false
                cmd == "M82" -> eAbsolute = true
                cmd == "M83" -> eAbsolute = false
                // G92 says where the head is, without moving it; once something is printed, the printed material stays
                // where it was in the old coordinates, which Pandy does not follow.
                cmd == "G92" -> {
                    if ((a.containsKey('X') || a.containsKey('Y') || a.containsKey('Z')) && printing && top > PURGE_HEIGHT)
                        report("g92", "", "G92 moves the coordinates after ${mm(top)} of print is on it; Pandy cannot follow the print there.")
                    a['E']?.let { e = it; if (depth == 0) eKnown = true else blockE = true }; a['X']?.let { x = it; kx = true }; a['Y']?.let { y = it; ky = true }; a['Z']?.let { z = it; kz = true }
                }
                cmd == "M622" -> { if (depth++ == 0) { blockXY = false; blockZ = false; blockE = false; preZ = z; preModes = Triple(absolute, eAbsolute, xyPlane) } }
                cmd == "M623" -> if (depth > 0 && --depth == 0) {
                    if (blockE) eKnown = false
                    if (Triple(absolute, eAbsolute, xyPlane) != preModes && printing && top > LEVEL)
                        report("modes", "", "a block the printer may skip changes the coordinate modes, which Pandy then does not know.")
                    if (blockXY) { kx = false; ky = false }
                    if (blockZ) { z = min(z, preZ); kz = false }
                }
                // Homing X or Y alone moves the head at its height, as a tool change does; homing Z lowers it to the bed.
                cmd == "G28" && (a.containsKey('X') || a.containsKey('Y')) && !a.containsKey('Z') -> {
                    anywhere(cmd); if (a.containsKey('X')) kx = false; if (a.containsKey('Y')) ky = false
                }
                cmd in TO_BED -> {
                    // Any print at all (a first layer too); the start sequence's purge lines only where tall.
                    if (printing && buckets.values.any { it.maxTop > LEVEL && counts(it) }) report("bed", "", "${cmd} drives the nozzle down to the bed after ${mm(top)} of print is on it.")
                    kx = false; ky = false; kz = false
                }
                // A tool change, the AMS's travel points and the first-layer scan move the head themselves: afterwards
                // it is not known in X and Y until a move names them.
                cmd.startsWith("T") && cmd.length > 1 && cmd.drop(1).all { it.isDigit() } -> { anywhere(cmd); kx = false; ky = false }
                cmd == "M620.1" -> if (a.containsKey('X') || a.containsKey('Y')) { anywhere(cmd); kx = false; ky = false }
                cmd == "M976" -> { anywhere(cmd); kx = false; ky = false }
                cmd in STAY -> {}
                // Unknown: it may move, and afterwards where the head is is not known either.
                else -> { anywhere(cmd); kx = false; ky = false; kz = false }
            }
        }

        /** A move from a position Pandy lost track of (after homing or an unknown command), at height [zLow] or above. */
        fun lost(zLow: Double) {
            if (!printing || top <= zLow + LEVEL) return
            val l = buckets.values.filter { it.maxTop > zLow + LEVEL && counts(it) }.maxByOrNull { it.maxTop } ?: return
            report("lost", l.label, "a move from where the head's position is not known reaches Z ${mm(zLow)}, below ${name(l.label)} (${mm(l.maxTop)} tall).")
        }

        /** A command the printer may carry out with moves of its own, at the current height, anywhere on the plate. */
        fun anywhere(cmd: String) {
            if (!printing || top <= z + LEVEL) return
            val l = buckets.values.filter { it.maxTop > z + LEVEL && counts(it) }.maxByOrNull { it.maxTop } ?: return
            val what = if (cmd == "M976") "The printer's first-layer scan (M976), which moves the head where Pandy cannot follow it,"
                else "$cmd may move the toolhead and"
            report("anywhere", l.label, "$what starts with the nozzle at Z ${mm(z)}, below ${name(l.label)} (${mm(l.maxTop)} tall).")
        }

        fun move(a: Map<Char, Double>, arc: Int) {
            fun target(axis: Char, cur: Double) = a[axis]?.takeIf { it.isFinite() }?.let { if (absolute) it else cur + it } ?: cur
            val nx = target('X', x); val ny = target('Y', y); val nz = target('Z', z)
            val ev = a['E']?.takeIf { it.isFinite() }
            // Absolute E with the coordinate unknown: any E may be an extrusion.
            val extruding = ev != null && (if (eAbsolute) !eKnown || ev > e + 1e-9 else ev > 1e-9)
            val path: List<P2> = if (arc != 0 && (a.containsKey('I') || a.containsKey('J'))) arcPoints(nx, ny, a['I'] ?: 0.0, a['J'] ?: 0.0, arc, (a['P'] ?: 0.0).toInt())
                else if (arc != 0 && a.containsKey('R')) radiusArc(nx, ny, a['R'] ?: Double.NaN, arc)
                else listOf(P2(x, y), P2(nx, ny))
            if (depth > 0) { if (nx != x || ny != y) blockXY = true; if (nz != z) blockZ = true; if (ev != null) blockE = true }
            val known = kx && ky && kz
            if (!known) {
                // Where the head is not known, the move's path is not either: it may cross the plate anywhere, so
                // nothing printed may be above it, and where it ends is checked once that is known.
                lost(min(z, nz))
                if (absolute) { kx = kx || a.containsKey('X'); ky = ky || a.containsKey('Y'); kz = kz || a.containsKey('Z') }
                if (kx && ky && kz) check(listOf(P2(nx, ny)), nz)
            } else check(path, min(z, nz))
            if (extruding) {
                val topZ = max(z, nz)
                val b = bucket(if (printing) label else START)
                // Only what lands on the plate: purge lines in front of it and the chute behind it are not.
                fun onPlate(p: P2) = p.x >= s.minX && p.x <= s.maxX && p.y >= s.minY && p.y <= s.maxY
                // The outline of a straight extrusion is its ends; only one crossing the plate's edge needs the part on it.
                val points = if (!known) listOf(P2(nx, ny)) else if (path.all(::onPlate)) path else densify(path)
                // The start sequence's low purge lines are left out altogether: only its tall deposits count.
                if (printing || topZ > PURGE_HEIGHT) for (p in points) if (p.x >= s.minX && p.x <= s.maxX && p.y >= s.minY && p.y <= s.maxY) {
                    b.add(topZ, p); if (topZ > top) top = topZ
                }
            }
            x = nx; y = ny; z = nz
            // Relative E moves the extruder's coordinate on too, for a later switch to absolute E.
            if (ev != null) e = if (eAbsolute) ev else e + ev
        }

        /** Points along an arc from the current position to (nx, ny) about the centre (x+i, y+j), [turns] extra circles. */
        fun arcPoints(nx: Double, ny: Double, i: Double, j: Double, dir: Int, turns: Int): List<P2> {
            val cx = x + i; val cy = y + j
            val r = sqrt(i * i + j * j)
            val a0 = atan2(y - cy, x - cx); val a1 = atan2(ny - cy, nx - cx)
            var sweep = a1 - a0
            if (dir > 0) { while (sweep <= 1e-9) sweep += 2 * PI } else { while (sweep >= -1e-9) sweep -= 2 * PI }
            sweep += dir * 2 * PI * turns.coerceIn(0, 100)
            val steps = max(4, ceil(abs(sweep) * max(r, 1.0) / 0.5).toInt().coerceAtMost(2000))
            return (0..steps).map { k -> val t = a0 + sweep * k / steps; P2(cx + r * cos(t), cy + r * sin(t)) }.toMutableList().also {
                it[0] = P2(x, y); it[it.lastIndex] = P2(nx, ny)
            }
        }

        /**
         * An arc given by its radius: the centre is on the chord's perpendicular bisector, on the side the direction
         * and the radius's sign choose (a negative radius is the longer way round). One that cannot be drawn (no
         * radius, a full circle, a chord longer than the diameter) may go anywhere.
         */
        fun radiusArc(nx: Double, ny: Double, r: Double, dir: Int): List<P2> {
            val dx = nx - x; val dy = ny - y; val d = sqrt(dx * dx + dy * dy)
            if (!r.isFinite() || r == 0.0 || d == 0.0 || d > 2 * abs(r) + 1e-6) { anywhere(if (dir < 0) "G2" else "G3"); return listOf(P2(x, y), P2(nx, ny)) }
            val h = sqrt(max(0.0, r * r - d * d / 4))
            // The centre to the left of the chord for counter-clockwise short arcs, to the right for clockwise ones.
            val side = (if (dir > 0) 1.0 else -1.0) * (if (r > 0) 1.0 else -1.0)
            val cx = x + dx / 2 - side * h * dy / d; val cy = y + dy / 2 + side * h * dx / d
            return arcPoints(nx, ny, cx - x, cy - y, dir, 0)
        }

        /** Extra points along long segments, so an extrusion's outline is the line's, not only its ends. */
        fun densify(path: List<P2>): List<P2> {
            if (path.size != 2) return path
            val (p, q) = path
            val len = Planar.distance(p, q)
            if (len <= 5.0) return path
            val k = ceil(len / 5.0).toInt().coerceAtMost(1000)
            return (0..k).map { P2(p.x + (q.x - p.x) * it / k, p.y + (q.y - p.y) * it / k) }
        }

        /** The start sequence's purge lines count only where they are tall. */
        fun counts(b: Bucket) = b.label != START || b.maxTop > PURGE_HEIGHT

        fun check(path: List<P2>, zLow: Double) {
            if (!printing || top <= zLow + LEVEL) return
            var px0 = Double.POSITIVE_INFINITY; var px1 = Double.NEGATIVE_INFINITY; var py0 = Double.POSITIVE_INFINITY; var py1 = Double.NEGATIVE_INFINITY
            for (p in path) { px0 = min(px0, p.x); px1 = max(px1, p.x); py0 = min(py0, p.y); py1 = max(py1, p.y) }
            for (b in buckets.values) {
                if (b.maxTop <= zLow + LEVEL || !counts(b)) continue
                // Far from everything here, out of the rod's reach and below the toolhead's top: nothing to check.
                val gx = max(0.0, max(b.minX - px1, px0 - b.maxX)); val gy = max(0.0, max(b.minY - py1, py0 - b.maxY))
                if (sqrt(gx * gx + gy * gy) >= c.radius && (b.maxTop <= zLow + c.heightToRod || gy >= SequentialPlate.rodReach(c)) && b.maxTop <= zLow + c.heightToLid) continue
                for ((h, r, allow) in TAPER) {
                    val hull = b.above(zLow + h); if (hull.isEmpty()) break
                    val d = distance(path, hull)
                    if (d < r - allow) { report("nozzle", b.label, "the nozzle, at Z ${mm(zLow)}, comes within ${mm(d)} of ${name(b.label)}, which is ${mm(b.maxTop)} tall."); break }
                }
                b.above(zLow + c.nozzleHeight).takeIf { it.isNotEmpty() }?.let { hull ->
                    val d = distance(path, hull)
                    if (d < c.radius - SLACK) report("toolhead", b.label, "the toolhead, ${mm(c.radius)} round the nozzle at Z ${mm(zLow)}, comes within ${mm(d)} of ${name(b.label)}, which is ${mm(b.maxTop)} tall.")
                }
                b.above(zLow + c.heightToRod).takeIf { it.isNotEmpty() }?.let { hull ->
                    val ys = Planar.yRange(hull)
                    val gap = max(ys.start - py1, py0 - ys.endInclusive)
                    if (gap < SequentialPlate.rodReach(c) - SLACK) report("rod", b.label, "the gantry rod, ${mm(c.heightToRod)} above the nozzle at Z ${mm(zLow)}, passes over ${name(b.label)}, which is ${mm(b.maxTop)} tall.")
                }
                if (b.above(zLow + c.heightToLid).isNotEmpty())
                    report("lid", b.label, "the toolhead, ${mm(c.heightToLid)} tall above the nozzle at Z ${mm(zLow)}, is lower than ${name(b.label)}, which is ${mm(b.maxTop)} tall.")
            }
        }

        fun distance(path: List<P2>, hull: List<P2>): Double {
            var best = Double.POSITIVE_INFINITY
            if (path.size == 1) return Planar.pointHull(path[0], hull)
            for (k in 0 until path.size - 1) { best = min(best, Planar.segmentHull(path[k], path[k + 1], hull)); if (best == 0.0) break }
            return best
        }
    }

    private fun mm(v: Double) = SequenceProblem.mm(v)
    internal fun ordinal(n: Int) = n.toString() + when { n % 100 in 11..13 -> "th"; n % 10 == 1 -> "st"; n % 10 == 2 -> "nd"; n % 10 == 3 -> "rd"; else -> "th" }
}
