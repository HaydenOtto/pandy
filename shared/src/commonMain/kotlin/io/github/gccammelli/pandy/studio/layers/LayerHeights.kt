// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.layers

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Layers of [height] mm from [from] to [to] mm above the object's bottom (Bambu Studio's and OrcaSlicer's height range
 * modifier, layer height only). Ranges win over adaptive and smoothed heights, and the planner puts a layer boundary on
 * both ends, so a range's layers are no thicker than [height] wherever the printer's limits allow (a range a few
 * tenths of a millimetre from another boundary may not split; the plan's notes say so).
 */
data class HeightRange(val from: Double, val to: Double, val height: Double)

/**
 * Adaptive layer heights from the surface's slope: thin where the surface is near horizontal, so the stair steps
 * stay small, thick on vertical walls. [quality] 0 prints as fast as the printer allows, 1 gives the finest layers.
 * [smoothing] (0 = off, up to 10) evens out sudden changes over about that many layers; [keepMin] never lets the
 * smoothing thicken the finest layers.
 */
data class Adaptive(val quality: Double = 0.5, val smoothing: Int = 0, val keepMin: Boolean = false) {
    init {
        require(quality in 0.0..1.0) { "Quality must be between 0 and 1." }
        require(smoothing in 0..MAX_SMOOTHING) { "Smoothing must be between 0 and $MAX_SMOOTHING." }
    }

    companion object { const val MAX_SMOOTHING = 10 }
}

/**
 * How one object's layer heights are made. Uniform (the process's layer height) unless it has [adaptive] heights, an
 * [imported] height profile from a project file (Bambu Studio's "z;height" pairs), or [ranges].
 */
data class LayerHeights(
    val adaptive: Adaptive? = null,
    val ranges: List<HeightRange> = emptyList(),
    val imported: List<Double>? = null,
) {
    val isUniform get() = adaptive == null && ranges.isEmpty() && imported == null

    companion object { val UNIFORM = LayerHeights() }
}

/**
 * The layer heights a slice may use. [first] is the first layer, [layer] the process's layer height, [min] and [max]
 * what every nozzle of the printer allows. The engines reject or (Bambu Studio) silently drop a height profile that
 * goes outside its nozzle's limits, so the planner never does.
 */
data class LayerLimits(val first: Double, val layer: Double, val min: Double, val max: Double) {
    init {
        require(first.isFinite() && first > 0) { "The first layer height must be positive." }
        require(layer.isFinite() && layer > 0) { "The layer height must be positive." }
        require(min.isFinite() && max.isFinite() && min > 0 && min <= max) { "Invalid layer height limits." }
    }

    fun allows(h: Double) = h >= min - TOLERANCE && h <= max + TOLERANCE

    companion object {
        /** The engines' floor and their default when a printer gives no minimum (Slicing.cpp). */
        const val ENGINE_MIN = 0.01
        const val DEFAULT_MIN = 0.07
        /** Bambu Studio's EPSILON in its limit check. */
        const val TOLERANCE = 1e-4

        /**
         * The limits for a printer: per nozzle, a zero minimum means 0.07 mm and a zero maximum three quarters of the
         * nozzle, as in the engines; over several nozzles, the narrowest range, so any nozzle can print every layer.
         * The process's own layer height widens the range, as the engines do.
         */
        /** A per-nozzle value: nozzle [i]'s, else the last one given (a list may name one value for all), else [default]. */
        private fun nth(values: List<Double>, i: Int, default: Double) = values.getOrNull(i) ?: values.lastOrNull() ?: default

        fun of(nozzles: List<Double>, mins: List<Double>, maxs: List<Double>, layer: Double, first: Double): LayerLimits {
            val count = maxOf(nozzles.size, mins.size, maxs.size, 1)
            var lo = ENGINE_MIN; var hi = Double.MAX_VALUE
            for (i in 0 until count) {
                val nozzle = nth(nozzles, i, 0.4)
                val m = nth(mins, i, 0.0).let { if (it == 0.0) DEFAULT_MIN else max(ENGINE_MIN, it) }
                val x = nth(maxs, i, 0.0).let { max(m, if (it == 0.0) 0.75 * nozzle else it) }
                lo = max(lo, m); hi = min(hi, x)
            }
            if (lo > hi) hi = lo
            return LayerLimits(first, layer, min(lo, layer), max(hi, layer))
        }
    }
}

/** A stack of layers from the bed up: each layer's thickness, the first one first. */
class LayerPlan(val heights: DoubleArray) {
    /** Each layer's top (print Z), summed the way the engines sum them. */
    val tops: DoubleArray = DoubleArray(heights.size).also { var z = 0.0; for (i in heights.indices) { z += heights[i]; it[i] = z } }
    val count get() = heights.size
    val top get() = tops.lastOrNull() ?: 0.0
    fun bottom(i: Int) = if (i == 0) 0.0 else tops[i - 1]
    val thinnest get() = heights.minOrNull() ?: 0.0
    val thickest get() = heights.maxOrNull() ?: 0.0
}

/** One object to plan: its name, height (its print Z top, from the bed) and where its target heights come from. */
class LayerInput(val name: String, val height: Double, val target: LayerTarget, val custom: Boolean, val ranges: List<HeightRange> = emptyList())

/** What came out for one object: its layers and the height profile the engine gets (null: the engine's own uniform layers). */
class ObjectLayers(val name: String, val height: Double, val plan: LayerPlan, val profile: List<Double>?)

/** A plate's layer plan: one entry per object, in order; [errors] stop the slice, [notes] tell the user what happened. */
class PlateLayers(val objects: List<ObjectLayers>, val errors: List<String>, val notes: List<String>, val shared: Boolean) {
    val custom get() = objects.any { it.profile != null }
}

/**
 * The target layer height over an object's height, in bins of [bin] mm from its bottom, and the heights a layer boundary
 * should land on ([features]: flat faces, range ends, the top).
 */
class LayerTarget(val bin: Double, val values: DoubleArray, val features: List<Double>)

/**
 * Plans layer heights the way Bambu Studio and OrcaSlicer slice them. The engines take a per-object height profile,
 * "z;height" pairs they interpolate; this planner works out every layer itself and hands the engine a stepped profile
 * that reproduces exactly those layers (see [profile]), so what the app shows, checks and stores is what is printed.
 *
 * Every layer is within the limits; the first is the process's first layer; the last one ends on the object's top; and
 * boundaries land on flat faces and range ends whenever the limits allow it.
 */
object LayerPlanner {
    /** Target bins: fine enough for the thinnest layers, coarse enough for a 300 mm part. */
    const val BIN = 0.01
    /** Taller than any printer (a model in the wrong units): targets stop here, and such an object can't have custom layers. */
    const val MAX_HEIGHT = 2000.0
    private const val MAX_LAYERS = 250_000
    private fun bins(height: Double) = ceil(min(height, MAX_HEIGHT) / BIN - 1e-6).toInt().coerceAtLeast(1)
    /** A face this close to horizontal is a flat face: a boundary lands on it rather than thinning layers around it. */
    private const val FLAT = 0.9999
    /** Flat area needed, at one height, for it to count as a feature (mm²): stray facets don't. */
    private const val FEATURE_AREA = 1.0
    private const val EPS = 1e-9
    /** Slack for layer counts: summed heights drift by far less, and 4.8 + 0.2000001 mm must still be one layer, not two. */
    private const val COUNT = 1e-6

    /**
     * The target heights for one object: [positions] and [indices] its mesh as placed (Z from 0 at its bottom), or no
     * mesh for uniform and range-only layers.
     */
    fun target(settings: LayerHeights, height: Double, limits: LayerLimits, positions: FloatArray? = null, indices: IntArray? = null): LayerTarget {
        val n = bins(height)
        val values = DoubleArray(n) { limits.layer.coerceIn(limits.min, limits.max) }
        val features = ArrayList<Double>()
        val adaptive = settings.adaptive
        when {
            adaptive != null && positions != null && indices != null -> {
                val slope = slopes(positions, indices, n, features)
                val e = limits.max - adaptive.quality * (limits.max - limits.min)
                for (i in 0 until n) values[i] = (if (slope[i] <= EPS) limits.max else e / slope[i]).coerceIn(limits.min, limits.max)
                if (adaptive.smoothing > 0) smooth(values, adaptive.smoothing * limits.layer / BIN / 2, adaptive.keepMin)
            }
            settings.imported != null -> {
                val p = settings.imported
                for (i in 0 until n) values[i] = profileAt(p, (i + 0.5) * BIN).coerceIn(limits.min, limits.max)
            }
        }
        for (r in settings.ranges) {
            val lo = max(0.0, r.from); val hi = min(height, r.to)
            if (hi - lo <= EPS) continue
            for (i in floor(lo / BIN + 1e-6).toInt() until min(n, ceil(hi / BIN - 1e-6).toInt())) values[i] = r.height
            features += lo; features += hi
        }
        return LayerTarget(BIN, values, features)
    }

    /** Max |normal.z| of the sloped faces crossing each bin; flat faces become features instead. */
    private fun slopes(p: FloatArray, ix: IntArray, n: Int, features: MutableList<Double>): DoubleArray {
        val tris = ix.size / 3
        val nz = DoubleArray(tris); val lo = IntArray(tris); val hi = IntArray(tris)
        val flats = HashMap<Long, Double>()
        var sloped = 0
        val order = ArrayList<Int>(tris)
        for (t in 0 until tris) {
            val a = ix[t * 3] * 3; val b = ix[t * 3 + 1] * 3; val c = ix[t * 3 + 2] * 3
            val ux = (p[b] - p[a]).toDouble(); val uy = (p[b + 1] - p[a + 1]).toDouble(); val uz = (p[b + 2] - p[a + 2]).toDouble()
            val vx = (p[c] - p[a]).toDouble(); val vy = (p[c + 1] - p[a + 1]).toDouble(); val vz = (p[c + 2] - p[a + 2]).toDouble()
            val cx = uy * vz - uz * vy; val cy = uz * vx - ux * vz; val cz = ux * vy - uy * vx
            val len = kotlin.math.sqrt(cx * cx + cy * cy + cz * cz)
            if (len < 1e-12) continue
            val s = abs(cz) / len
            val z0 = minOf(p[a + 2], p[b + 2], p[c + 2]).toDouble(); val z1 = maxOf(p[a + 2], p[b + 2], p[c + 2]).toDouble()
            if (s >= FLAT) {
                val key = kotlin.math.round((z0 + z1) / 2 * 1000).toLong()
                flats[key] = (flats[key] ?: 0.0) + len / 2
                continue
            }
            nz[t] = s; lo[t] = floor(z0 / BIN).toInt().coerceIn(0, n - 1); hi[t] = max(lo[t], ceil(z1 / BIN).toInt() - 1).coerceIn(0, n - 1)
            order += t; sloped++
        }
        for ((key, area) in flats) if (area >= FEATURE_AREA) features += key / 1000.0
        // Steepest-to-flattest painting: each bin takes the first (largest) slope that covers it; "next" skips painted bins.
        order.sortByDescending { nz[it] }
        val out = DoubleArray(n)
        val next = IntArray(n + 1) { it }
        fun find(i: Int): Int { var r = i; while (next[r] != r) r = next[r]; var j = i; while (next[j] != r) { val k = next[j]; next[j] = r; j = k }; return r }
        for (t in order) {
            var i = find(lo[t])
            while (i <= hi[t]) { out[i] = nz[t]; next[i] = i + 1; i = find(i + 1) }
        }
        return out
    }

    /** Gaussian smoothing with [sigma] bins; [keepMin]: a bin never ends up thicker than it was. */
    private fun smooth(v: DoubleArray, sigma: Double, keepMin: Boolean) {
        if (sigma < 0.5) return
        val r = ceil(3 * sigma).toInt()
        val w = DoubleArray(2 * r + 1) { val d = (it - r).toDouble(); kotlin.math.exp(-d * d / (2 * sigma * sigma)) }
        val src = v.copyOf()
        for (i in v.indices) {
            var s = 0.0; var ws = 0.0
            for (k in max(-r, -i)..min(r, src.lastIndex - i)) { s += src[i + k] * w[k + r]; ws += w[k + r] }
            val smoothed = s / ws
            v[i] = if (keepMin) min(src[i], smoothed) else smoothed
        }
    }

    /** A height profile's height at [z], as the engines read it: linear between points, flat past the last. */
    fun profileAt(profile: List<Double>, z: Double): Double {
        require(profile.size >= 4 && profile.size % 2 == 0) { "A height profile is z;height pairs." }
        if (z <= profile[0]) return profile[1]
        var i = 0
        while (i + 2 < profile.size && profile[i + 2] <= z) i += 2
        if (i + 2 >= profile.size) return profile[i + 1]
        val z1 = profile[i]; val z2 = profile[i + 2]
        return profile[i + 1] + (profile[i + 3] - profile[i + 1]) * (z - z1) / (z2 - z1) // z1 <= z < z2: never the same height
    }

    /**
     * The layers for [target] up to [height]: the first layer, then each layer as thick as the target allows over the
     * whole layer (the thinnest target it spans), landing on [extra] and the target's features where the limits allow.
     */
    fun plan(target: LayerTarget, height: Double, limits: LayerLimits, extra: List<Double> = emptyList()): LayerPlan {
        val out = ArrayList<Double>()
        out += limits.first
        var z = limits.first
        if (height <= limits.first + limits.min - EPS) return LayerPlan(out.toDoubleArray())
        val features = landings(target.features + extra + height, height, limits)
        var fi = 0
        while (z < height - 1e-7) {
            while (features[fi] <= z + 1e-7) fi++ // the last feature is the top, above z
            val f = features[fi]
            val gap = f - z
            var h = desired(target, z, limits)
            // Within two layers of a feature, split what is left evenly; also when the step would leave a rest that can't be split
            // into legal layers (0.40 mm between 0.12 and 0.18 mm layers: 3 x 0.133, not 0.18 + 0.18 + 0.04).
            if (gap <= 2 * h + limits.min - EPS || !splittable(gap - h, limits)) h = landing(gap, h, limits) ?: if (fi >= features.size - 1) min(h, gap) else h
            if (gap - h < 1e-7 && h - gap < 1e-7) h = gap
            out += h; z += h
        }
        return LayerPlan(out.toDoubleArray())
    }

    /** Features a boundary can land on: sorted, one minimum layer apart, above the first layer, the top always kept. */
    private fun landings(candidates: List<Double>, height: Double, limits: LayerLimits): List<Double> {
        val sorted = candidates.filter { it.isFinite() && it > limits.first + EPS && it < height - EPS }.distinct().sorted()
        val kept = ArrayList<Double>()
        var last = limits.first
        for (f in sorted) {
            if (f - last < limits.min - EPS || height - f < limits.min - EPS) continue
            kept += f; last = f
        }
        kept += height
        return kept
    }

    /** The thickest layer from [z] that is no thicker than the target anywhere it spans. */
    private fun desired(target: LayerTarget, z: Double, limits: LayerLimits): Double {
        // Walk the bins up from z: a layer ending in bin i spans bins lo..i, so it may be as thick as their thinnest
        // target (and must reach into bin i). The thickest such layer wins; shrinking from the maximum instead would let
        // a thin stretch further up thin this layer too (a stray extra layer before a range).
        val lo = floor(z / target.bin + 1e-4).toInt().coerceAtLeast(0)
        var best = 0.0; var m = Double.MAX_VALUE; var i = lo
        while (i <= target.values.lastIndex) {
            val start = i * target.bin - z
            if (start >= limits.max - EPS) break
            m = min(m, target.values[i])
            val end = (i + 1) * target.bin - z
            val h = min(m, end)
            if (h > start + EPS && h > best) best = h
            if (m <= start + EPS) break // nothing longer can fit
            i++
        }
        if (i > target.values.lastIndex && m > best) best = m // past the last bin: no limit but what was seen
        return best.coerceIn(limits.min, limits.max)
    }

    /** Whether [rest] is nothing, or some number of layers within the limits. */
    private fun splittable(rest: Double, limits: LayerLimits): Boolean =
        rest <= 1e-7 || floor(rest / limits.min + COUNT).toInt() >= max(1, ceil(rest / limits.max - COUNT).toInt())

    /** Splits [gap] into equal layers no thicker than [want] where possible; null when no count fits the limits. */
    private fun landing(gap: Double, want: Double, limits: LayerLimits): Double? {
        val fewest = max(1, ceil(gap / limits.max - COUNT).toInt())
        val most = floor(gap / limits.min + COUNT).toInt()
        if (most < fewest) return null
        val n = ceil(gap / want - COUNT).toInt().coerceIn(fewest, most)
        return if (n == 1) gap else gap / n
    }

    /**
     * The plan for a whole plate. [shared] (a prime tower, which the engines only build when every object's layers are
     * the same where they overlap): one stack for every object, each height as thin as the most demanding object there
     * asks; each object then prints the part of the stack below its top. Otherwise each object has its own stack.
     */
    fun plate(all: List<LayerInput>, limits: LayerLimits, shared: Boolean): PlateLayers {
        // An object taller than any printer (problems() says so) is not planned: no millions of layers for a typo.
        if (all.any { !(it.height <= MAX_HEIGHT) }) return PlateLayers(all.map { ObjectLayers(it.name, it.height, LayerPlan(doubleArrayOf(limits.first)), null) },
            emptyList(), emptyList(), false)
        val inputs = all
        val errors = ArrayList<String>(); val notes = ArrayList<String>()
        if (inputs.none { it.custom }) return PlateLayers(inputs.map { ObjectLayers(it.name, it.height, uniform(it.height, limits), null) }, errors, notes, false)
        if (!limits.allows(limits.first)) errors += "The first layer (${formatNumber(limits.first)} mm) is outside this printer's " +
            "${formatNumber(limits.min)}–${formatNumber(limits.max)} mm: variable layer heights can't start on it."
        val objects = if (shared && inputs.size > 1) {
            val tallest = inputs.maxOf { it.height }
            val n = bins(tallest)
            val values = DoubleArray(n) { limits.max }
            for (input in inputs) for (i in 0 until min(n, input.target.values.size)) values[i] = min(values[i], input.target.values[i])
            val stack = plan(LayerTarget(BIN, values, inputs.flatMap { it.target.features + it.height }), tallest, limits, inputs.map { it.height })
            notes += "With the prime tower, every object prints the same layers: one stack, as fine at each height as the finest object needs there."
            val (master, ends) = sharedProfile(stack, inputs.map { it.height })
            inputs.mapIndexed { i, input ->
                val k = prefix(stack, input.height)
                ObjectLayers(input.name, input.height, LayerPlan(stack.heights.copyOfRange(0, k)), if (stack.count > 1) master.subList(0, ends[i]).toList() else null)
            }
        } else inputs.map { input ->
            val p = if (input.custom) plan(input.target, input.height, limits) else null
            // Too short for a second layer of its own: no profile, so the engine's own layers, and the plan says so.
            if (p == null || p.count <= 1) ObjectLayers(input.name, input.height, uniform(input.height, limits), null)
            else ObjectLayers(input.name, input.height, p, profile(p, p.count, input.height))
        }
        for ((i, o) in objects.withIndex()) for (r in inputs[i].ranges) {
            val thick = o.plan.heights.indices.filter { j -> val mid = o.plan.bottom(j) + o.plan.heights[j] / 2; mid > r.from && mid < r.to && o.plan.heights[j] > r.height + 1e-9 }
            if (thick.isNotEmpty() && o.profile != null) notes += "${o.name}: the printer's limits can't split the ${formatNumber(r.from)}–${formatNumber(r.to)} mm range into ${formatNumber(r.height)} mm layers " +
                "everywhere: ${thick.size} of them are up to ${formatNumber(kotlin.math.round(thick.maxOf { o.plan.heights[it] } * 1000) / 1000)} mm."
        }
        for (o in objects) {
            val profile = o.profile ?: continue
            engineRejects(profile, o.height, limits)?.let { errors += "${o.name}: the layer height profile $it." }
            val tops = engineTops(profile, o.height, limits)
            if (tops.size != o.plan.count || tops.indices.any { abs(tops[it] - o.plan.tops[it]) > 1e-6 })
                errors += "${o.name}: the slicer would not print the planned layers."
        }
        if (shared && objects.size > 1) {
            val ref = objects.maxBy { it.plan.count }.plan.tops
            if (objects.any { o -> o.profile == null || o.plan.tops.indices.any { abs(o.plan.tops[it] - ref[it]) > 5e-5 } })
                errors += "The objects' layers don't line up, which the prime tower needs."
        }
        return PlateLayers(objects, errors, notes, shared && inputs.size > 1)
    }

    /** The layers an engine prints without a profile: the first layer, then the process's layer height. */
    fun uniform(height: Double, limits: LayerLimits): LayerPlan {
        val f = limits.first; val l = limits.layer
        val tops = engineTops(listOf(0.0, f, f, f, f, l, max(height, f + l), l), height, limits)
        return LayerPlan(DoubleArray(tops.size) { if (it == 0) tops[0] else tops[it] - tops[it - 1] })
    }

    /** Problems with an object's settings for these limits: they stop the slice, with what to change. */
    fun problems(name: String, settings: LayerHeights, height: Double, limits: LayerLimits): List<String> {
        val out = ArrayList<String>()
        if (!settings.isUniform && !(height <= MAX_HEIGHT)) out += "$name is ${formatNumber(round2(height))} mm tall, taller than any printer: check its units."
        val ranges = settings.ranges.sortedBy { it.from }
        for (r in ranges) {
            val what = "$name: the ${formatNumber(r.height)} mm range from ${formatNumber(r.from)} to ${formatNumber(r.to)} mm"
            when {
                !(r.from.isFinite() && r.to.isFinite() && r.height.isFinite()) || r.to <= r.from -> out += "$what is empty."
                !limits.allows(r.height) -> out += "$what is outside this printer's ${formatNumber(limits.min)}–${formatNumber(limits.max)} mm."
                r.from >= height -> out += "$what is above the object (${formatNumber(round2(height))} mm tall)."
                min(r.to, height) - max(r.from, 0.0) < limits.min - EPS -> out += "$what is thinner than one layer."
            }
        }
        ranges.zipWithNext().forEach { (a, b) -> if (b.from < a.to - EPS) out += "$name: the ranges ${formatNumber(a.from)}–${formatNumber(a.to)} and ${formatNumber(b.from)}–${formatNumber(b.to)} mm overlap." }
        settings.imported?.let { if (parse(format(it)) == null) out += "$name: the imported layer heights can't be read." }
        return out
    }

    private fun round2(v: Double) = kotlin.math.round(v * 100) / 100

    /** How many layers of [stack] an object of [height] prints: the engines take a layer while its middle is below the top. */
    fun prefix(stack: LayerPlan, height: Double): Int {
        var k = 1
        while (k < stack.count && stack.bottom(k) + stack.heights[k] / 2 < height) k++
        return k
    }

    /**
     * The engine profile that makes it print the first [count] layers of [plan] on an object of [height] (the last of
     * them reaching its top; shared stacks use [sharedProfile]). A layer is two
     * points of its own height (its bottom and three quarters up), so the engines' interpolation, which looks the
     * height up just above each layer's bottom, reads exactly that layer's height; the last point is at the top.
     */
    fun profile(plan: LayerPlan, count: Int, height: Double): List<Double> {
        val out = ArrayList<Double>(count * 4 + 4)
        for (i in 0 until count - 1) { val b = plan.bottom(i); val h = plan.heights[i]; out += b; out += h; out += b + 0.75 * h; out += h }
        val last = count - 1; val b = plan.bottom(last); val h = plan.heights[last]
        out += b; out += h
        out += height; out += h
        return out
    }

    /**
     * The layer tops an engine slices from [profile] for an object of [height] (Slicing.cpp generate_object_layers'
     * rules: a fixed first layer, then each layer's height looked up just above its bottom, while its middle is
     * below the top). The app checks its profiles against this before handing them over.
     */
    fun engineTops(profile: List<Double>, height: Double, limits: LayerLimits): List<Double> {
        val out = ArrayList<Double>()
        var printZ = limits.first; out += printZ
        val minH = limits.min
        var idx = 0
        var sliceZ = printZ + 0.5 * minH
        while (sliceZ < height) {
            var next = idx + 2
            while (next < profile.size && sliceZ >= profile[next]) { idx = next; next += 2 }
            var h = profile[idx + 1]
            if (next < profile.size) h += (profile[next + 1] - h) * (sliceZ - profile[idx]) / (profile[next] - profile[idx])
            sliceZ = printZ + 0.5 * h
            if (sliceZ >= height) break
            printZ += h; out += printZ
            sliceZ = printZ + 0.5 * minH
            if (out.size > MAX_LAYERS) break // past any real object (MAX_HEIGHT at the engines' 0.01 mm floor)
        }
        return out
    }

    /**
     * One profile for a shared stack, and where each object's ends ([tops]: each object's height). OrcaSlicer only
     * builds a prime tower when every object's profile is, number for number, the start of the tallest's (Bambu Studio
     * compares the layers they make, which this also satisfies), so all objects cut theirs from this one: the stack's
     * two points per layer, plus a point at every object's top, of the height of the layer it is in. Those extra points
     * change nothing: the engines look each layer's height up below its three-quarter point.
     */
    fun sharedProfile(stack: LayerPlan, tops: List<Double>): Pair<List<Double>, List<Int>> {
        // A top inside the first layer's lower part would leave its object two points, fewer than the engines read: a
        // point halfway up gives it three (inert, like the others).
        val first = stack.heights[0] // a plan always has its first layer
        val stops = (tops + tops.filter { it < 0.75 * first }.map { it / 2 }).distinct().sorted()
        val out = ArrayList<Double>(); val endAt = HashMap<Double, Int>()
        fun point(z: Double, h: Double) {
            if (out.size >= 2 && out[out.size - 2] >= z) return // a top on a point already there
            out += z; out += h
        }
        var si = 0
        fun stopsBelow(limit: Double, h: Double, inclusive: Boolean) {
            while (si < stops.size && (stops[si] < limit || inclusive && stops[si] == limit)) {
                val z = stops[si]
                if (out.size >= 2 && out[out.size - 2] == z) endAt[z] = out.size
                else { point(z, h); endAt[z] = out.size }
                si++
            }
        }
        for (i in 0 until stack.count) {
            val b = stack.bottom(i); val h = stack.heights[i]
            stopsBelow(b, h, inclusive = false)
            point(b, h)
            stopsBelow(b, h, inclusive = true)
            stopsBelow(b + 0.75 * h, h, inclusive = false)
            point(b + 0.75 * h, h)
            stopsBelow(b + 0.75 * h, h, inclusive = true)
            stopsBelow(if (i + 1 < stack.count) stack.tops[i] else Double.POSITIVE_INFINITY, h, inclusive = false)
        }
        return out to tops.map { endAt.getValue(it) }
    }

    /**
     * Why an engine would not use [profile] as given, or null: Bambu Studio silently replaces a profile whose last point
     * isn't the object's top, whose first height isn't the first layer, or that has a height beyond the nozzle's limits.
     */
    fun engineRejects(profile: List<Double>, height: Double, limits: LayerLimits): String? = when {
        profile.size <= 4 || profile.size % 2 != 0 -> "too few points"
        profile[0] != 0.0 -> "does not start at the bed"
        abs(profile[profile.size - 2] - height) > 1e-3 -> "does not end at the object's top"
        profile[1] != limits.first -> "does not start with the first layer"
        (1 until profile.size step 2).any { !limits.allows(profile[it]) } -> "has a layer beyond the printer's limits"
        (2 until profile.size step 2).any { profile[it] <= profile[it - 2] } -> "is not in height order"
        else -> null
    }

    /**
     * What the sliced G-code shows against the plan: [gcodeTops] are its layer Z heights (every object's, in any
     * order). Each planned layer of an object with a profile must be there; an engine that ignored a profile prints
     * other heights, and the preview would not show what the user set. Raft layers shift everything up: not checked.
     */
    fun verify(gcodeTops: List<Double>, plate: PlateLayers, raft: Boolean): List<String> {
        if (raft) return emptyList()
        if (gcodeTops.isEmpty()) return plate.objects.filter { it.profile != null }.map { "${it.name}: none of its ${it.plan.count} planned layers are in the sliced file. Check the preview before printing." }
        val sorted = gcodeTops.sorted().toDoubleArray()
        fun near(z: Double): Boolean {
            var lo = 0; var hi = sorted.size - 1
            while (lo < hi) { val mid = (lo + hi) / 2; if (sorted[mid] < z) lo = mid + 1 else hi = mid }
            return abs(sorted[lo] - z) <= GCODE_Z || (lo > 0 && abs(sorted[lo - 1] - z) <= GCODE_Z)
        }
        return plate.objects.filter { it.profile != null }.mapNotNull { o ->
            val missing = o.plan.tops.count { !near(it) }
            if (missing == 0) null else "${o.name}: $missing of its ${o.plan.count} planned layers are not in the sliced file. Check the preview before printing."
        }
    }

    /**
     * The plate's messages an object's sheet shows: its own ("Name: …" or "Name is …") and the plate's (about no object
     * in [names]), not another object's.
     */
    fun forObject(name: String, names: List<String>, messages: List<String>): List<String> {
        fun about(text: String, n: String) = text.startsWith("$n:") || text.startsWith("$n is ")
        return messages.filter { about(it, name) || names.none { n -> about(it, n) } }
    }

    /** G-code layer heights are written with three decimals or more. */
    const val GCODE_Z = 0.0011

    /** "z;h;z;h" as the 3MF stores it. */
    fun format(profile: List<Double>): String = profile.joinToString(";") { formatNumber(it) }

    /** Plain decimal (no exponent), the shortest digits that read back as the same double. */
    fun formatNumber(v: Double): String {
        val s = v.toString()
        val e = s.indexOf('E')
        if (e < 0) return s
        // Kotlin writes tiny and huge values with an exponent; the 3MF readers want plain decimals: move the point.
        val neg = s.startsWith('-')
        val mantissa = s.substring(if (neg) 1 else 0, e); val exp = s.substring(e + 1).toInt()
        val point = mantissa.indexOf('.') // Kotlin writes d.dddE±x
        val digits = mantissa.replace(".", "")
        val at = point + exp
        val plain = when {
            at <= 0 -> "0." + "0".repeat(-at) + digits
            at >= digits.length -> digits + "0".repeat(at - digits.length) + ".0"
            else -> digits.substring(0, at) + "." + digits.substring(at)
        }.trimStart('0').let { if (it.startsWith('.')) "0$it" else it }
        return (if (neg) "-" else "") + plain.trimEnd('0').let { if (it.endsWith('.')) it + "0" else it }
    }

    fun parse(text: String): List<Double>? = text.split(';').map { it.trim().toDoubleOrNull() ?: return null }.takeIf { it.size >= 4 && it.size % 2 == 0 }
}
