// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.model

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** A point on the bed, in millimetres. */
data class P2(val x: Double, val y: Double)

/**
 * Plane geometry for the print-sequence checks: convex hulls and the distances between points, segments and hulls.
 * A hull is a list of points in counter-clockwise order; one or two points (a dot or a stroke) are hulls too, and the
 * empty list is no hull at all (every distance to it is infinite).
 */
object Planar {
    /** The convex hull of [points] (Andrew's monotone chain), counter-clockwise, without repeated or collinear points. */
    fun hull(points: Collection<P2>): List<P2> {
        val sorted = points.filter { it.x.isFinite() && it.y.isFinite() }.distinct().sortedWith(compareBy({ it.x }, { it.y }))
        if (sorted.size < 3) return sorted
        val out = ArrayList<P2>(sorted.size + 1)
        for (pass in 0..1) {
            val start = out.size
            for (p in if (pass == 0) sorted else sorted.asReversed()) {
                while (out.size >= start + 2 && cross(out[out.size - 2], out[out.size - 1], p) <= 0.0) out.removeAt(out.size - 1)
                out.add(p)
            }
            out.removeAt(out.size - 1)
        }
        return out
    }

    /** Twice the signed area of the triangle o, a, b: positive when b is to the left of o→a. */
    fun cross(o: P2, a: P2, b: P2) = (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)

    fun distance(a: P2, b: P2): Double { val dx = a.x - b.x; val dy = a.y - b.y; return sqrt(dx * dx + dy * dy) }

    /** Distance from [p] to the segment a–b. */
    fun pointSegment(p: P2, a: P2, b: P2): Double {
        val dx = b.x - a.x; val dy = b.y - a.y
        val len2 = dx * dx + dy * dy
        if (len2 == 0.0) return distance(p, a)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / len2).coerceIn(0.0, 1.0)
        return distance(p, P2(a.x + t * dx, a.y + t * dy))
    }

    /** Whether the segments a–b and c–d touch or cross. */
    fun segmentsIntersect(a: P2, b: P2, c: P2, d: P2): Boolean {
        val d1 = cross(c, d, a); val d2 = cross(c, d, b); val d3 = cross(a, b, c); val d4 = cross(a, b, d)
        if (((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0)) && ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0))) return true
        fun on(p: P2, q: P2, r: P2) = min(p.x, q.x) <= r.x && r.x <= max(p.x, q.x) && min(p.y, q.y) <= r.y && r.y <= max(p.y, q.y)
        return (d1 == 0.0 && on(c, d, a)) || (d2 == 0.0 && on(c, d, b)) || (d3 == 0.0 && on(a, b, c)) || (d4 == 0.0 && on(a, b, d))
    }

    /** Distance between the segments a–b and c–d (0 when they touch). */
    fun segmentSegment(a: P2, b: P2, c: P2, d: P2): Double =
        if (segmentsIntersect(a, b, c, d)) 0.0
        else min(min(pointSegment(a, c, d), pointSegment(b, c, d)), min(pointSegment(c, a, b), pointSegment(d, a, b)))

    /** Whether [p] is inside or on the convex [hull] (of three or more points). */
    fun inside(p: P2, hull: List<P2>): Boolean {
        if (hull.size < 3) return false
        for (i in hull.indices) if (cross(hull[i], hull[(i + 1) % hull.size], p) < 0.0) return false
        return true
    }

    /** Distance from the segment a–b to the convex [hull]: 0 when the segment touches or enters it. */
    fun segmentHull(a: P2, b: P2, hull: List<P2>): Double = when (hull.size) {
        0 -> Double.POSITIVE_INFINITY
        1 -> pointSegment(hull[0], a, b)
        2 -> segmentSegment(a, b, hull[0], hull[1])
        else -> if (inside(a, hull) || inside(b, hull)) 0.0
            else hull.indices.minOf { segmentSegment(a, b, hull[it], hull[(it + 1) % hull.size]) }
    }

    /** Distance between two convex hulls: 0 when they touch or overlap. */
    fun hullHull(h1: List<P2>, h2: List<P2>): Double {
        if (h1.isEmpty() || h2.isEmpty()) return Double.POSITIVE_INFINITY
        if (h1.size == 1) return pointHull(h1[0], h2)
        if (h2.size == 1) return pointHull(h2[0], h1)
        if (h1.any { inside(it, h2) } || h2.any { inside(it, h1) }) return 0.0
        var best = Double.POSITIVE_INFINITY
        for (i in edges(h1)) for (j in edges(h2)) {
            best = min(best, segmentSegment(h1[i], h1[(i + 1) % h1.size], h2[j], h2[(j + 1) % h2.size]))
            if (best == 0.0) return 0.0
        }
        return best
    }

    fun pointHull(p: P2, hull: List<P2>): Double = segmentHull(p, p, hull)

    /** The edges to walk: a two-point hull is one edge, not a closed loop of two. */
    private fun edges(h: List<P2>) = if (h.size == 2) 0 until 1 else h.indices

    /** The smallest and largest y of [hull]. */
    fun yRange(hull: List<P2>): ClosedFloatingPointRange<Double> = hull.minOf { it.y }..hull.maxOf { it.y }
}
