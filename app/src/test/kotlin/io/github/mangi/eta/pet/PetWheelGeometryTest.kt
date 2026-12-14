package io.github.mangi.eta.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot
import kotlin.math.roundToInt

class PetWheelGeometryTest {
    @Test
    fun `left and right points mirror about the supplied hub at a constant radius`() {
        val hub = PetWheelPoint(97.5f, 241.25f)
        val radius = 151.5f
        listOf(1, 2, 3, 7, 20).forEach { count ->
            val left = PetWheelGeometry.points(hub, radius, right = false, count = count)
            val right = PetWheelGeometry.points(hub, radius, right = true, count = count)

            assertEquals(count, left.size)
            assertEquals(count, right.size)
            left.indices.forEach { index ->
                assertEquals(2 * hub.x, left[index].x + right[index].x, EPSILON)
                assertEquals(left[index].y, right[index].y, EPSILON)
                assertEquals(radius, distance(hub, left[index]), EPSILON)
                assertEquals(radius, distance(hub, right[index]), EPSILON)
                assertTrue(left[index].x > hub.x)
                assertTrue(right[index].x < hub.x)
                if (index > 0) assertTrue(left[index].y > left[index - 1].y)
            }
        }
    }

    @Test
    fun `seven actions use fixed halfmoon angles leaving the hub and arc ends unselected`() {
        val hub = PetWheelPoint(50f, 250f)
        val radius = 120f
        val buttonRadius = 21f
        val points = PetWheelGeometry.points(hub, radius, right = false, count = 7)

        assertEquals(7, points.size)
        assertEquals(hub.x + radius, points[3].x, EPSILON)
        assertEquals(hub.y, points[3].y, EPSILON)
        assertTrue(points.first().y > hub.y - radius)
        assertTrue(points.first().y < hub.y)
        assertTrue(points.last().y > hub.y)
        assertTrue(points.last().y < hub.y + radius)
        points.forEachIndexed { index, point ->
            assertEquals(index, PetWheelGeometry.hit(points, point.x, point.y, buttonRadius))
        }
        assertNull(PetWheelGeometry.hit(points, hub.x, hub.y, buttonRadius))
        assertNull(PetWheelGeometry.hit(points, hub.x, hub.y - radius, buttonRadius))
        assertNull(PetWheelGeometry.hit(points, hub.x, hub.y + radius, buttonRadius))
        assertNull(PetWheelGeometry.hit(points, hub.x - radius, hub.y, buttonRadius))
        points.forEachIndexed { index, point ->
            val angle = Math.toRadians((-75 + index * 25).toDouble())
            assertEquals(hub.x + kotlin.math.cos(angle).toFloat() * radius, point.x, EPSILON)
            assertEquals(hub.y + kotlin.math.sin(angle).toFloat() * radius, point.y, EPSILON)
        }
    }

    @Test
    fun `production fit uses exactly 120dp orbit 42dp buttons and fixed seven angles`() {
        listOf(0.75f, 1f, 1.5f, 2.625f, 3f).forEach { density ->
            val placement = requireNotNull(fit(density = density, petX = 240f * density,
                petY = 800f * density, left = 0, top = 0, right = (1000 * density).roundToInt(),
                bottom = (2000 * density).roundToInt()))
            assertEquals(120f * density, placement.orbit, EPSILON)
            assertEquals(21f * density, placement.buttonRadius, EPSILON)
            assertEquals(120f * density, placement.arcRadius, EPSILON)
            val expected = floatArrayOf(-75f, -50f, -25f, 0f, 25f, 50f, 75f)
            placement.points.forEachIndexed { index, point ->
                val angle = Math.toRadians(expected[index].toDouble())
                assertEquals(placement.hub.x + kotlin.math.cos(angle).toFloat() * 120f * density,
                    point.x, EPSILON)
                assertEquals(placement.hub.y + kotlin.math.sin(angle).toFloat() * 120f * density,
                    point.y, EPSILON)
            }
        }
    }

    @Test
    fun `zero radius and zero or one item count have defined geometry`() {
        val hub = PetWheelPoint(-20f, 70f)
        listOf(Int.MIN_VALUE, -1, 0).forEach { count ->
            assertTrue(PetWheelGeometry.points(hub, 80f, false, count).isEmpty())
        }
        assertEquals(listOf(hub, hub, hub), PetWheelGeometry.points(hub, 0f, false, 3))
        listOf(false, true).forEach { right ->
            val single = PetWheelGeometry.points(hub, 80f, right, 1).single()
            assertEquals(hub.x + if (right) -80f else 80f, single.x, EPSILON)
            assertEquals(hub.y, single.y, EPSILON)
        }
    }

    @Test
    fun `invalid point geometry is rejected without treating negative world coordinates as invalid`() {
        listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach { invalid ->
            assertTrue(PetWheelGeometry.points(PetWheelPoint(invalid, 0f), 80f, false, 7).isEmpty())
            assertTrue(PetWheelGeometry.points(PetWheelPoint(0f, invalid), 80f, false, 7).isEmpty())
            assertTrue(PetWheelGeometry.points(PetWheelPoint(0f, 0f), invalid, false, 7).isEmpty())
        }
        assertTrue(PetWheelGeometry.points(PetWheelPoint(0f, 0f), -1f, false, 7).isEmpty())
        assertEquals(7, PetWheelGeometry.points(PetWheelPoint(-100f, -200f), 80f, false, 7).size)
    }

    @Test
    fun `fitted left and right wheels mirror in world coordinates with nonzero insets`() {
        val left = requireNotNull(fit(petX = 104.25f, petY = 872.5f))
        val right = requireNotNull(fit(petX = 943.75f, petY = 872.5f, rightEdge = true))

        assertFalse(left.right)
        assertTrue(right.right)
        assertWorldHub(left, 104.25f, 872.5f)
        assertWorldHub(right, 943.75f, 872.5f)
        assertEquals(left.orbit, right.orbit, EPSILON)
        assertEquals(left.clearRadius, right.clearRadius, EPSILON)
        assertEquals(left.arcRadius, right.arcRadius, EPSILON)
        assertEquals(left.top, right.top)
        assertEquals(left.height, right.height)
        left.points.indices.forEach { index ->
            val leftWorldX = left.left + left.points[index].x
            val rightWorldX = right.left + right.points[index].x
            assertEquals(24f + 1024f, leftWorldX + rightWorldX, EPSILON)
            assertEquals(left.top + left.points[index].y, right.top + right.points[index].y, EPSILON)
        }
    }

    @Test
    fun `world hub is the supplied pet body center not the sprite canvas or window center`() {
        // An offset, asymmetric body inside a larger sprite canvas. No Android view is needed.
        val spriteX = 41f
        val spriteY = 270f
        val scale = 1.25f
        val bodyLeft = 18f
        val bodyTop = 42f
        val bodyWidth = 48f
        val bodyHeight = 72f
        val bodyCenterX = spriteX + (bodyLeft + bodyWidth / 2) * scale
        val bodyCenterY = spriteY + (bodyTop + bodyHeight / 2) * scale
        val placement = requireNotNull(fit(
            petX = bodyCenterX, petY = bodyCenterY,
            petHalfWidth = bodyWidth * scale / 2, petHalfHeight = bodyHeight * scale / 2,
        ))

        assertWorldHub(placement, bodyCenterX, bodyCenterY)
        placement.points.forEach { point ->
            assertEquals(placement.orbit, distance(placement.hub, point), EPSILON)
        }
    }

    @Test
    fun `top and bottom constrained windows keep the fractional pet anchor rather than recentering it`() {
        val centered = requireNotNull(fit(petX = 104.5f, petY = 872.25f))
        listOf(72f + 180.25f, 1672f - 180.25f).forEach { petY ->
            val placement = requireNotNull(fit(petX = 104.5f, petY = petY))

            assertEquals("Constrained space must not scale the 120dp design", centered.orbit, placement.orbit, EPSILON)
            assertTrue(placement.top >= 72)
            assertTrue(placement.top + placement.height <= 1672)
            // Integer window rounding must not change the real, fractional body center.
            assertWorldHub(placement, 104.5f, petY)
        }
    }

    @Test
    fun `translating safe bounds and pet together preserves window local geometry`() {
        val original = requireNotNull(fit())
        val dx = 137
        val dy = 219
        val translated = requireNotNull(fit(
            left = 24 + dx, top = 72 + dy, right = 1024 + dx, bottom = 1672 + dy,
            petX = 104f + dx, petY = 872f + dy,
        ))

        assertEquals(original.left + dx, translated.left)
        assertEquals(original.top + dy, translated.top)
        assertEquals(original.width, translated.width)
        assertEquals(original.height, translated.height)
        assertEquals(original.hub, translated.hub)
        assertEquals(original.points, translated.points)
        assertEquals(original.orbit, translated.orbit, EPSILON)
        assertWorldHub(translated, 104f + dx, 872f + dy)
    }

    @Test
    fun `pet hole includes every body corner plus margin and stays inside the decorative arc`() {
        listOf(0f to 0f, 12f to 12f, 46f to 46f).forEach { (halfWidth, halfHeight) ->
            listOf(1f, 2f).forEach { density ->
                val placement = requireNotNull(fit(
                    left = 0, top = 0, right = 2400, bottom = 3200,
                    petX = 300f, petY = 1600f, density = density,
                    petHalfWidth = halfWidth * density, petHalfHeight = halfHeight * density,
                ))
                val cornerDistance = hypot(halfWidth * density, halfHeight * density)
                assertTrue(placement.clearRadius + EPSILON >= cornerDistance + 12f * density)
                assertTrue(placement.arcRadius > placement.clearRadius)
                placement.points.forEach { point ->
                    // Include pressed growth and shadow, not only the nominal touch circle.
                    assertTrue(distance(placement.hub, point) - 36f * density + EPSILON >= placement.clearRadius)
                }
            }
        }
    }

    @Test
    fun `large protected pet still gets a full-size wheel that leaves its body and hit area clear`() {
        listOf(false, true).forEach { rightEdge ->
            val x = if (rightEdge) 944f else 104f
            val placement = requireNotNull(fit(petX = x, petHalfWidth = 110f, petHalfHeight = 90f, rightEdge = rightEdge))
            val petBounds = requireNotNull(placement.petBounds)
            assertEquals(120f, placement.orbit, EPSILON)
            assertEquals(x - 110f - 12f, placement.left + petBounds.left, EPSILON)
            assertEquals(x + 110f + 12f, placement.left + petBounds.right, EPSILON)
            assertEquals(872f - 90f - 12f, placement.top + petBounds.top, EPSILON)
            assertEquals(872f + 90f + 12f, placement.top + petBounds.bottom, EPSILON)
            assertUsable(placement, 24, 72, 1024, 1672)
        }
    }

    @Test
    fun `every fitted button and its full shadow stay in safe bounds at both edges and varied dpi`() {
        listOf(0.75f, 1f, 1.5f, 2.625f, 3f).forEach { density ->
            val left = (24 * density).roundToInt()
            val top = (72 * density).roundToInt()
            val right = (1024 * density).roundToInt()
            val bottom = (1672 * density).roundToInt()
            val shadowReach = 30f * density // 27dp radial blur plus the 3dp vertical offset
            listOf(false, true).forEach { rightEdge ->
                listOf(1, 2, 7, 20).forEach { count ->
                    val petX = if (rightEdge) right - 80f * density else left + 80f * density
                    val petY = (top + bottom) / 2f + 0.25f
                    val placement = requireNotNull(fit(
                        left, top, right, bottom, petX, petY,
                        32f * density, 44f * density, density, rightEdge, count,
                    ))
                    assertWorldHub(placement, petX, petY)
                    assertEquals(count, placement.points.size)
                    assertTrue(placement.left >= left)
                    assertTrue(placement.top >= top)
                    assertTrue(placement.left + placement.width <= right)
                    assertTrue(placement.top + placement.height <= bottom)
                    assertTrue(placement.arcRadius > placement.clearRadius)
                    placement.points.forEachIndexed { index, point ->
                        val worldX = placement.left + point.x
                        val worldY = placement.top + point.y
                        assertTrue("left shadow: dpi=$density count=$count edge=$rightEdge", worldX - shadowReach >= left - EPSILON)
                        assertTrue("right shadow: dpi=$density count=$count edge=$rightEdge", worldX + shadowReach <= right + EPSILON)
                        assertTrue(worldY - shadowReach >= top - EPSILON)
                        assertTrue(worldY + shadowReach <= bottom + EPSILON)
                        assertTrue(point.x - shadowReach >= -EPSILON)
                        assertTrue(point.x + shadowReach <= placement.width + EPSILON)
                        assertTrue(point.y - shadowReach >= -EPSILON)
                        assertTrue(point.y + shadowReach <= placement.height + EPSILON)
                        assertTrue(distance(placement.hub, point) - shadowReach + EPSILON >= placement.clearRadius)
                        assertEquals(index, PetWheelGeometry.hit(placement.points, point.x, point.y, placement.buttonRadius))
                        if (index > 0) {
                            assertTrue(distance(point, placement.points[index - 1]) + EPSILON >= 2 * placement.buttonRadius + 8f * density)
                        }
                    }
                    assertNull(PetWheelGeometry.hit(placement.points, placement.hub.x, placement.hub.y, placement.buttonRadius))
                }
            }
        }
    }

    @Test
    fun `dpi scaling scales radii and world points without moving the pet anchor`() {
        listOf(false, true).forEach { rightEdge ->
            val petX = if (rightEdge) 944f else 104f
            val base = requireNotNull(fit(petX = petX, rightEdge = rightEdge))
            listOf(0.75f, 1.5f, 2f, 2.625f, 3f).forEach { density ->
                val scaled = requireNotNull(fit(
                    left = (24 * density).roundToInt(), top = (72 * density).roundToInt(),
                    right = (1024 * density).roundToInt(), bottom = (1672 * density).roundToInt(),
                    petX = petX * density, petY = 872f * density,
                    petHalfWidth = 32f * density, petHalfHeight = 44f * density,
                    density = density, rightEdge = rightEdge,
                ))
                assertWorldHub(scaled, petX * density, 872f * density)
                assertEquals(base.orbit * density, scaled.orbit, EPSILON)
                assertEquals(base.clearRadius * density, scaled.clearRadius, EPSILON)
                assertEquals(base.buttonRadius * density, scaled.buttonRadius, EPSILON)
                assertEquals(base.arcRadius * density, scaled.arcRadius, EPSILON)
                base.points.indices.forEach { index ->
                    assertEquals((base.left + base.points[index].x) * density, scaled.left + scaled.points[index].x, EPSILON)
                    assertEquals((base.top + base.points[index].y) * density, scaled.top + scaled.points[index].y, EPSILON)
                }
            }
        }
    }

    @Test
    fun `full sized wheel fits the reported whale girl position and the mirrored opposite corners`() {
        // 480 dpi, usable portrait y = 156..2280; 90dp whale-girl rendered at 5x atlas scale.
        for (rightEdge in listOf(false, true)) {
            val petX = if (rightEdge) 925f else 190f
            for (petY in listOf(338.5f, 393.5f, 1235.5f, 2132.5f)) {
                // Use the wider swimming hitbox as well as the visible contentBox.
                val placement = requireNotNull(fit(left = 0, top = 156, right = 1080, bottom = 2280,
                    petX = petX, petY = petY, petHalfWidth = 180f, petHalfHeight = 147.5f,
                    density = 3f, rightEdge = rightEdge))
                assertEquals(360f, placement.orbit, EPSILON)
                assertEquals(63f, placement.buttonRadius, EPSILON)
                assertTrue(placement.protects(petX - placement.left, petY - placement.top))
                assertUsable(placement, 0, 156, 1080, 2280)
            }
        }
    }

    @Test
    fun `all positions on both sides remain selectable over varied densities and pet sizes`() {
        for (dpi in listOf(.75f, 1f, 1.5f, 2.625f, 3f)) {
            val left = (8 * dpi).roundToInt()
            val top = (52 * dpi).roundToInt()
            val right = left + (350 * dpi).roundToInt()
            val bottom = top + (706 * dpi).roundToInt()
            for (size in listOf(15f, 45f, 90f)) {
                val halfWidth = .62f * size * dpi
                val halfHeight = .55f * size * dpi
                for (rightEdge in listOf(false, true)) {
                    val petX = if (rightEdge) right - halfWidth else left + halfWidth
                    for (step in 0..20) {
                        val petY = top + halfHeight + (bottom - top - 2 * halfHeight) * (step / 20f)
                        val placement = requireNotNull(fit(left, top, right, bottom, petX, petY,
                            halfWidth, halfHeight, dpi, rightEdge))
                        assertEquals(120f * dpi, placement.orbit, EPSILON)
                        assertUsable(placement, left, top, right, bottom)
                    }
                }
            }
        }
    }

    @Test
    fun `short landscape rotates the arc instead of shrinking a wheel that can still fit`() {
        val placement = requireNotNull(fit(right = 1904, bottom = 252, petX = 1810f, petY = 162f,
            rightEdge = true))
        assertTrue(placement.arcStart in listOf(15f, 195f))
        assertEquals(120f, placement.orbit, EPSILON)
        assertUsable(placement, 24, 72, 1904, 252)
    }

    @Test
    fun `only a genuinely small viewport scales the icons and still preserves seven distinct targets`() {
        val placement = requireNotNull(fit(left = 0, top = 0, right = 190, bottom = 190,
            petX = 169f, petY = 95f, petHalfWidth = 12f, petHalfHeight = 16f, rightEdge = true))
        assertTrue(placement.designDensity in .55f..<1f)
        assertEquals(120 * placement.designDensity, placement.arcRadius, EPSILON)
        assertEquals(21 * placement.designDensity, placement.buttonRadius, EPSILON)
        assertUsable(placement, 0, 0, 190, 190)
    }

    @Test
    fun `a viewport with no space for usable targets or a pet covering it still requests a list`() {
        assertNull(fit(left = 0, top = 0, right = 74, bottom = 74, petX = 37f, petY = 37f,
            petHalfWidth = 1f, petHalfHeight = 1f))
        assertNull(fit(left = 0, top = 0, right = 600, bottom = 900, petX = 300f, petY = 450f,
            petHalfWidth = 300f, petHalfHeight = 450f))
    }

    private fun assertUsable(placement: PetWheelPlacement, left: Int, top: Int, right: Int, bottom: Int) {
        assertTrue(placement.left >= left)
        assertTrue(placement.top >= top)
        assertTrue(placement.left + placement.width <= right)
        assertTrue(placement.top + placement.height <= bottom)
        assertEquals(7, placement.points.size)
        val padding = 30 * placement.designDensity
        placement.points.forEachIndexed { index, p ->
            assertTrue(p.x - padding >= -EPSILON && p.x + padding <= placement.width + EPSILON)
            assertTrue(p.y - padding >= -EPSILON && p.y + padding <= placement.height + EPSILON)
            assertFalse(placement.protects(p.x, p.y))
            assertEquals(index, PetWheelGeometry.hit(placement.points, p.x, p.y, placement.buttonRadius))
            assertEquals(placement.orbit, distance(placement.hub, p), EPSILON)
            val angle = Math.toDegrees(kotlin.math.atan2((p.y - placement.hub.y).toDouble(),
                (p.x - placement.hub.x).toDouble()))
            val sweep = (angle - placement.arcStart + 720) % 360
            assertTrue(sweep <= 150 + EPSILON || sweep >= 360 - EPSILON)
            placement.petBounds?.let { pet ->
                assertTrue(p.x + padding < pet.left || p.x - padding > pet.right ||
                    p.y + padding < pet.top || p.y - padding > pet.bottom)
            }
            if (index > 0) assertTrue(distance(p, placement.points[index - 1]) + EPSILON >=
                2 * placement.buttonRadius + 8 * placement.designDensity)
        }
    }

    @Test
    fun `invalid fit bounds counts and out of bounds anchors are rejected`() {
        assertNull(fit(right = 24))
        assertNull(fit(right = 23))
        assertNull(fit(bottom = 72))
        assertNull(fit(bottom = 71))
        listOf(Int.MIN_VALUE, -1, 0, 21, Int.MAX_VALUE).forEach { count -> assertNull(fit(count = count)) }
        listOf(23.99f, 1024.01f).forEach { x -> assertNull(fit(petX = x)) }
        listOf(71.99f, 1672.01f).forEach { y -> assertNull(fit(petY = y)) }
        // Horizontal safe-boundary anchors are valid when a single inward button fits.
        assertTrue(fit(petX = 24f, count = 1) != null)
        assertTrue(fit(petX = 1024f, rightEdge = true, count = 1) != null)
    }

    @Test
    fun `nonfinite anchors body sizes and density and negative dimensions are rejected`() {
        listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach { invalid ->
            assertNull(fit(petX = invalid))
            assertNull(fit(petY = invalid))
            assertNull(fit(petHalfWidth = invalid))
            assertNull(fit(petHalfHeight = invalid))
            assertNull(fit(density = invalid))
        }
        assertNull(fit(petHalfWidth = -0.01f))
        assertNull(fit(petHalfHeight = -0.01f))
        assertNull(fit(density = 0f))
        assertNull(fit(density = -1f))
        assertTrue(fit(petHalfWidth = 0f, petHalfHeight = 0f) != null)
    }

    @Test
    fun `gaps between adjacent fitted icons do not select the nearest icon`() {
        listOf(false, true).forEach { rightEdge ->
            val placement = requireNotNull(fit(petX = if (rightEdge) 944f else 104f, rightEdge = rightEdge))
            placement.points.zipWithNext().forEach { (first, second) ->
                val gap = PetWheelPoint((first.x + second.x) / 2, (first.y + second.y) / 2)
                assertTrue(distance(gap, first) > placement.buttonRadius)
                assertTrue(distance(gap, second) > placement.buttonRadius)
                assertNull(PetWheelGeometry.hit(placement.points, gap.x, gap.y, placement.buttonRadius))
            }
        }
    }

    @Test
    fun `hit selects nearest overlapping target and uses an inclusive circular boundary`() {
        val points = listOf(PetWheelPoint(10f, 20f), PetWheelPoint(50f, 20f))
        assertEquals(1, PetWheelGeometry.hit(points, 38f, 20f, 30f))
        listOf(PetWheelPoint(20f, 20f), PetWheelPoint(0f, 20f), PetWheelPoint(10f, 10f),
            PetWheelPoint(10f, 30f), PetWheelPoint(16f, 28f)).forEach { boundary ->
            assertEquals(0, PetWheelGeometry.hit(points, boundary.x, boundary.y, 10f))
        }
        assertNull(PetWheelGeometry.hit(points, 20.01f, 20f, 10f))
        assertNull(PetWheelGeometry.hit(points, 19f, 29f, 10f))
        assertEquals(0, PetWheelGeometry.hit(points, 10f, 20f, 0f))
        assertNull(PetWheelGeometry.hit(points, 10.01f, 20f, 0f))
        assertNull(PetWheelGeometry.hit(emptyList(), 10f, 20f, 10f))
    }

    @Test
    fun `hit rejects invalid inputs and ignores malformed points without reindexing`() {
        val points = listOf(PetWheelPoint(Float.NaN, 20f), PetWheelPoint(10f, Float.POSITIVE_INFINITY),
            PetWheelPoint(10f, 20f), PetWheelPoint(Float.NEGATIVE_INFINITY, 20f))
        assertEquals(2, PetWheelGeometry.hit(points, 10f, 20f, 0f))
        assertNull(PetWheelGeometry.hit(points.take(2), 10f, 20f, 10f))
        listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach { invalid ->
            assertNull(PetWheelGeometry.hit(points, invalid, 20f, 10f))
            assertNull(PetWheelGeometry.hit(points, 10f, invalid, 10f))
            assertNull(PetWheelGeometry.hit(points, 10f, 20f, invalid))
        }
        assertNull(PetWheelGeometry.hit(points, 10f, 20f, -1f))
    }

    // Only a named-argument fixture: every test invokes the production fitter and hit detector.
    private fun fit(
        left: Int = 24, top: Int = 72, right: Int = 1024, bottom: Int = 1672,
        petX: Float = 104f, petY: Float = 872f,
        petHalfWidth: Float = 32f, petHalfHeight: Float = 44f,
        density: Float = 1f, rightEdge: Boolean = false, count: Int = 7,
    ): PetWheelPlacement? = PetWheelGeometry.fit(
        left, top, right, bottom, petX, petY, petHalfWidth, petHalfHeight, density, rightEdge, count,
    )

    private fun assertWorldHub(placement: PetWheelPlacement, x: Float, y: Float) {
        assertEquals(x, placement.left + placement.hub.x, EPSILON)
        assertEquals(y, placement.top + placement.hub.y, EPSILON)
    }

    private fun distance(first: PetWheelPoint, second: PetWheelPoint): Float =
        hypot(first.x - second.x, first.y - second.y)

    private companion object {
        const val EPSILON = 0.01f
    }
}
