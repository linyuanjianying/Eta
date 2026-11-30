package io.github.mangi.eta.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PetWheelGeometryTest {
    @Test
    fun `left and right wheel positions mirror around screen center`() {
        val width = 480f
        val height = 320f
        val density = 1.5f
        val left = PetWheelGeometry.points(width, height, density, right = false, count = 7)
        val right = PetWheelGeometry.points(width, height, density, right = true, count = 7)

        assertEquals(left.size, right.size)
        left.indices.forEach { index ->
            assertTrue(abs((left[index].x + right[index].x) - width) < 0.001f)
            assertTrue(abs(left[index].y - right[index].y) < 0.001f)
        }
        assertTrue(left.first().y < height / 2)
        assertTrue(left.last().y > height / 2)
        assertTrue(left[3].x > left.first().x)
        assertTrue(right[3].x < right.first().x)
    }

    @Test
    fun `hit selects nearest item within inclusive radius and rejects distant points`() {
        val points = PetWheelGeometry.points(400f, 300f, 1f, right = false, count = 3)

        assertEquals(1, PetWheelGeometry.hit(points, points[1].x, points[1].y, 26f))
        assertEquals(1, PetWheelGeometry.hit(points, points[1].x + 10f, points[1].y, 10f))
        assertNull(PetWheelGeometry.hit(points, points[1].x + 10.01f, points[1].y, 10f))
        assertNull(PetWheelGeometry.hit(points, 200f, 150f, 5f))
    }

    @Test
    fun `zero or one item count has defined geometry`() {
        assertTrue(PetWheelGeometry.points(300f, 200f, 1f, right = false, count = 0).isEmpty())
        val single = PetWheelGeometry.points(300f, 200f, 1f, right = true, count = 1).single()
        assertTrue(abs(single.x - 200f) < 0.001f)
        assertTrue(single.y.isFinite())
    }
}
