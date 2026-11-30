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
    fun `seven actions use half segment centers at the production size`() {
        val points = PetWheelGeometry.points(360f, 420f, 1f, right = false, count = 7)

        assertEquals(7, points.size)
        assertEquals(164f, points[3].x, 0.001f)
        assertEquals(210f, points[3].y, 0.001f)
        points.forEachIndexed { index, point ->
            val angle = -kotlin.math.PI / 2 + (index + 0.5) * kotlin.math.PI / 7
            assertEquals(26f + kotlin.math.cos(angle).toFloat() * 138f, point.x, 0.001f)
            assertEquals(210f + kotlin.math.sin(angle).toFloat() * 138f, point.y, 0.001f)
            assertEquals(index, PetWheelGeometry.hit(points, point.x, point.y, 26f))
        }
        assertNull(PetWheelGeometry.hit(points, 26f, 210f, 26f))
        assertNull(PetWheelGeometry.hit(points, 26f, 72f, 26f))
    }

    @Test
    fun `scaled and constrained geometry stays finite in mirrored bounds`() {
        listOf(Triple(360f, 420f, 1f), Triple(1080f, 1260f, 3f), Triple(52f, 52f, 1f)).forEach { (width, height, density) ->
            val left = PetWheelGeometry.points(width, height, density, right = false, count = 7)
            val right = PetWheelGeometry.points(width, height, density, right = true, count = 7)
            left.indices.forEach { index ->
                assertTrue(left[index].x in 0f..width && left[index].y in 0f..height)
                assertEquals(width, left[index].x + right[index].x, 0.001f)
                assertEquals(left[index].y, right[index].y, 0.001f)
            }
        }
    }

    @Test
    fun `invalid geometry and hit inputs are rejected`() {
        listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY).forEach { invalid ->
            assertTrue(PetWheelGeometry.points(invalid, 420f, 1f, false, 7).isEmpty())
            assertTrue(PetWheelGeometry.points(360f, invalid, 1f, false, 7).isEmpty())
            assertTrue(PetWheelGeometry.points(360f, 420f, invalid, false, 7).isEmpty())
        }
        val points = PetWheelGeometry.points(360f, 420f, 1f, false, 7)
        assertNull(PetWheelGeometry.hit(points, Float.NaN, 210f, 26f))
        assertNull(PetWheelGeometry.hit(points, 164f, Float.POSITIVE_INFINITY, 26f))
        assertNull(PetWheelGeometry.hit(points, 164f, 210f, -1f))
        assertNull(PetWheelGeometry.hit(points, 164f, 210f, Float.NaN))
    }

    @Test
    fun `zero or one item count has defined geometry`() {
        assertTrue(PetWheelGeometry.points(300f, 200f, 1f, right = false, count = 0).isEmpty())
        val single = PetWheelGeometry.points(300f, 200f, 1f, right = true, count = 1).single()
        assertTrue(abs(single.x - 200f) < 0.001f)
        assertTrue(single.y.isFinite())
    }
}
