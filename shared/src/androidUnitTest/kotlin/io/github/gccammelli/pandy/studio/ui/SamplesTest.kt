package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Shapes
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class SamplesTest {
    /** Every edge is shared by exactly two triangles, in opposite directions: a closed, consistently wound surface. */
    private fun closed(m: Mesh): Boolean {
        val edges = HashMap<Long, Int>()
        for (t in 0 until m.triangleCount) for (e in 0 until 3) {
            val a = m.indices[t * 3 + e]; val b = m.indices[t * 3 + (e + 1) % 3]
            edges.merge(a.toLong() shl 32 or b.toLong(), 1, Int::plus)
        }
        return edges.all { (k, n) -> n == 1 && edges[(k and 0xFFFFFFFFL) shl 32 or (k ushr 32)] == 1 }
    }

    @Test fun theSamplesAreTheFunOnesFirstAndAllLoad() = runBlocking {
        assertEquals(listOf("Benchy", "Pandy", "Gear", "Cube"), Samples.all.map { it.first })
        for ((name, load) in Samples.all) {
            val b = load().bounds()
            assertTrue(b.min.z >= -0.001f && b.size.x > 5f && b.size.y > 5f && b.size.z > 5f, "$name: $b")
            assertTrue(b.size.x <= 180f && b.size.y <= 180f, "$name fits the smallest bed") // an A1 mini's
        }
    }

    @Test fun benchyIsTheBoatAtItsRealSize() = runBlocking {
        val benchy = Samples.all.first { it.first == "Benchy" }.second()
        val size = benchy.bounds().size
        assertEquals(60f, size.x, 0.2f); assertEquals(31f, size.y, 0.3f); assertEquals(48f, size.z, 0.2f)
        assertTrue(benchy.triangleCount in 10_000..25_000, "light enough for a phone: ${benchy.triangleCount}")
        assertEquals(0f, benchy.bounds().min.z, 0.001f)
    }

    @Test fun pandySitsFlatAndEveryPartIsAClosedShape() {
        val pandy = Shapes.pandy()
        val b = pandy.bounds()
        assertEquals(0f, b.min.z, 0.001f); assertEquals(35.6f, b.size.z, 0.5f)
        assertTrue(b.size.x in 25f..40f && b.size.y in 20f..40f, "$b")
        // Flat on the bed: a good few points of the body and feet lie on it.
        assertTrue((0 until pandy.vertexCount).count { pandy.positions[it * 3 + 2] == 0f } > 60)
        assertTrue(closed(Shapes.ellipsoid(0f, 0f, 10f, 5f, 4f, 3f))); assertTrue(closed(Shapes.ellipsoid(0f, 0f, 2f, 5f, 4f, 6f))) // also when pressed flat
        assertTrue(closed(pandy))
        val two = Shapes.merged(listOf(Shapes.box(1f, 1f, 1f), Shapes.box(2f, 2f, 2f)))
        assertEquals(16, two.vertexCount); assertEquals(24, two.triangleCount); assertEquals(8, two.indices.drop(36).min())
    }
}
