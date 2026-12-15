// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.model

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlanarTest {
    private fun near(expected: Double, actual: Double, eps: Double = 1e-9) = assertTrue(abs(expected - actual) <= eps, "expected $expected, got $actual")
    private fun square(x: Double, y: Double, s: Double) = listOf(P2(x, y), P2(x + s, y), P2(x + s, y + s), P2(x, y + s))

    @Test fun hullKeepsTheCornersCounterClockwise() {
        val pts = square(0.0, 0.0, 10.0) + listOf(P2(5.0, 5.0), P2(5.0, 0.0), P2(0.0, 5.0), P2(10.0, 10.0))
        val h = Planar.hull(pts)
        assertEquals(4, h.size)
        assertEquals(setOf(P2(0.0, 0.0), P2(10.0, 0.0), P2(10.0, 10.0), P2(0.0, 10.0)), h.toSet())
        for (i in h.indices) assertTrue(Planar.cross(h[i], h[(i + 1) % h.size], h[(i + 2) % h.size]) > 0)
    }

    @Test fun degenerateHulls() {
        assertEquals(emptyList(), Planar.hull(emptyList()))
        assertEquals(listOf(P2(1.0, 1.0)), Planar.hull(listOf(P2(1.0, 1.0), P2(1.0, 1.0))))
        assertEquals(setOf(P2(0.0, 0.0), P2(4.0, 4.0)), Planar.hull(listOf(P2(0.0, 0.0), P2(2.0, 2.0), P2(4.0, 4.0), P2(1.0, 1.0))).toSet())
        assertEquals(emptyList(), Planar.hull(listOf(P2(Double.NaN, 0.0), P2(Double.POSITIVE_INFINITY, 1.0))))
    }

    @Test fun distances() {
        val a = square(0.0, 0.0, 10.0); val b = square(20.0, 0.0, 10.0)
        near(10.0, Planar.hullHull(a, b))
        near(0.0, Planar.hullHull(a, square(5.0, 5.0, 10.0)))
        near(0.0, Planar.hullHull(a, square(2.0, 2.0, 1.0)), 0.0) // one inside the other
        near(0.0, Planar.hullHull(a, square(10.0, 0.0, 5.0))) // touching edges
        near(sqrt(200.0), Planar.hullHull(a, square(20.0, 20.0, 5.0)))
        near(5.0, Planar.pointHull(P2(15.0, 5.0), a))
        near(0.0, Planar.pointHull(P2(5.0, 5.0), a))
        near(3.0, Planar.segmentHull(P2(13.0, -5.0), P2(13.0, 15.0), a))
        near(0.0, Planar.segmentHull(P2(-5.0, 5.0), P2(15.0, 5.0), a)) // crossing it, both ends outside
        assertEquals(Double.POSITIVE_INFINITY, Planar.hullHull(a, emptyList()))
        assertEquals(Double.POSITIVE_INFINITY, Planar.segmentHull(P2(0.0, 0.0), P2(1.0, 1.0), emptyList()))
        // Dots and strokes as hulls.
        near(5.0, Planar.hullHull(listOf(P2(15.0, 5.0)), a))
        near(5.0, Planar.hullHull(a, listOf(P2(15.0, 5.0))))
        near(2.0, Planar.hullHull(listOf(P2(12.0, -10.0), P2(12.0, 20.0)), a))
        near(1.0, Planar.hullHull(listOf(P2(0.0, 0.0), P2(10.0, 0.0)), listOf(P2(0.0, 1.0), P2(10.0, 1.0))))
        near(5.0, Planar.segmentHull(P2(0.0, 0.0), P2(0.0, 0.0), listOf(P2(3.0, 4.0))))
        assertEquals(0.0..10.0, Planar.yRange(a))
    }

    @Test fun segmentsTouchingAtAnEndOrCollinear() {
        assertTrue(Planar.segmentsIntersect(P2(0.0, 0.0), P2(1.0, 0.0), P2(1.0, 0.0), P2(2.0, 5.0)))
        assertTrue(Planar.segmentsIntersect(P2(0.0, 0.0), P2(4.0, 0.0), P2(2.0, 0.0), P2(6.0, 0.0)))
        assertTrue(!Planar.segmentsIntersect(P2(0.0, 0.0), P2(1.0, 0.0), P2(2.0, 0.0), P2(3.0, 0.0)))
        near(1.0, Planar.segmentSegment(P2(0.0, 0.0), P2(1.0, 0.0), P2(2.0, 0.0), P2(3.0, 0.0)))
    }

    /** Hull distances agree with the closest pair of points sampled along both outlines. */
    @Test fun hullDistanceMatchesSampling() {
        val r = Random(7)
        repeat(300) {
            fun poly(cx: Double, cy: Double) = Planar.hull(List(3 + r.nextInt(8)) { P2(cx + r.nextDouble(-10.0, 10.0), cy + r.nextDouble(-10.0, 10.0)) })
            val a = poly(r.nextDouble(0.0, 60.0), r.nextDouble(0.0, 60.0)); val b = poly(r.nextDouble(0.0, 60.0), r.nextDouble(0.0, 60.0))
            fun samples(h: List<P2>) = h.indices.flatMap { i -> val p = h[i]; val q = h[(i + 1) % h.size]; (0..200).map { t -> P2(p.x + (q.x - p.x) * t / 200, p.y + (q.y - p.y) * t / 200) } }
            val d = Planar.hullHull(a, b)
            val overlap = a.any { Planar.inside(it, b) } || b.any { Planar.inside(it, a) } ||
                a.indices.any { i -> b.indices.any { j -> Planar.segmentsIntersect(a[i], a[(i + 1) % a.size], b[j], b[(j + 1) % b.size]) } }
            if (overlap) assertEquals(0.0, d)
            else {
                val sampled = samples(a).minOf { p -> samples(b).minOf { q -> Planar.distance(p, q) } }
                assertTrue(d <= sampled + 1e-9 && sampled - d < 0.2, "hull $d, sampled $sampled")
            }
        }
    }
}
