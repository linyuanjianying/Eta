package io.github.mangi.eta.pet

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

internal data class PetWheelPoint(val x: Float, val y: Float)

/** Window coordinates are separate from the real pet anchor: clamping a window must not move the hub. */
internal data class PetWheelPlacement(
    val left: Int, val top: Int, val width: Int, val height: Int,
    val hub: PetWheelPoint, val orbit: Float, val clearRadius: Float,
    val buttonRadius: Float, val right: Boolean, val points: List<PetWheelPoint>,
) {
    val arcRadius: Float get() = orbit
}

internal object PetWheelGeometry {
    fun points(center: PetWheelPoint, radius: Float, right: Boolean, count: Int): List<PetWheelPoint> {
        if (count <= 0 || !center.x.isFinite() || !center.y.isFinite() || !radius.isFinite() || radius < 0) return emptyList()
        return (0 until count).map { i ->
            // Production has seven fixed Tabler actions; retain the generic helper for other counts.
            val angle = if (count == 7) (-75 + i * 25) * PI / 180
                else -PI / 2 + (i + .5) * PI / count
            PetWheelPoint(center.x + (if (right) -1 else 1) * cos(angle).toFloat() * radius,
                center.y + sin(angle).toFloat() * radius)
        }
    }

    /** Fit an inward half-wheel without ever relocating the pet; an inaccessible edge uses the list. */
    fun fit(left: Int, top: Int, right: Int, bottom: Int, petX: Float, petY: Float,
        petHalfWidth: Float, petHalfHeight: Float, density: Float, rightEdge: Boolean, count: Int): PetWheelPlacement? {
        if (count !in 1..20 || right <= left || bottom <= top ||
            listOf(petX, petY, petHalfWidth, petHalfHeight, density).any { !it.isFinite() } ||
            density <= 0 || petHalfWidth < 0 || petHalfHeight < 0 ||
            petX !in left.toFloat()..right.toFloat() || petY !in top.toFloat()..bottom.toFloat()) return null
        val fixed = count == 7
        val button = (if (fixed) 21 else 26) * density
        val padding = (if (fixed) 30 else 36) * density // entire circle/shadow and round track caps
        val clear = hypot(petHalfWidth, petHalfHeight) + 12 * density
        if (!clear.isFinite()) return null
        val spacingRadius = (2 * button + 8 * density) / (2 * sin(PI / (2 * count)).toFloat())
        val minimum = if (fixed) 120 * density else maxOf(spacingRadius, clear + 50 * density)
        val vertical = min(petY - top, bottom - petY) - padding - 1f
        val inward = (if (rightEdge) petX - left else right - petX) - padding - 1f
        val available = min(vertical, inward)
        if (available < minimum || (fixed && clear + padding > minimum)) return null
        // Never resize or move the production design to squeeze around an edge or a large pet.
        val orbit = if (fixed) minimum else maxOf(156 * density, minimum).coerceAtMost(available)
        val extent = orbit + padding
        val windowTop = floor(petY - extent).toInt().coerceAtLeast(top)
        val windowBottom = ceil(petY + extent).toInt().coerceAtMost(bottom)
        val hub = PetWheelPoint(petX - left, petY - windowTop)
        val points = points(hub, orbit, rightEdge, count)
        if (points.any { it.x - padding < 0 || it.x + padding > right - left ||
                it.y - padding < 0 || it.y + padding > windowBottom - windowTop }) return null
        return PetWheelPlacement(left, windowTop, right - left, windowBottom - windowTop,
            hub, orbit, clear, button, rightEdge, points)
    }

    fun hit(points: List<PetWheelPoint>, x: Float, y: Float, radius: Float): Int? {
        if (!x.isFinite() || !y.isFinite() || !radius.isFinite() || radius < 0) return null
        return points.indices.filter { points[it].x.isFinite() && points[it].y.isFinite() }
            .minByOrNull { hypot(points[it].x - x, points[it].y - y) }?.takeIf {
                hypot(points[it].x - x, points[it].y - y) <= radius
            }
    }
}

/** A long hold explains, never executes. Consumption survives leaving the icon or switching targets. */
internal class PetWheelHoldState {
    var active: Boolean = false
        private set
    var target: Int? = null
        private set
    var hint: Int? = null
        private set
    private var entered = 0L
    private var consumed = false

    fun begin() {
        active = true; target = null; hint = null; entered = 0; consumed = false
    }
    fun move(next: Int?, now: Long) {
        if (!active || target == next) return
        target = next; hint = if (consumed) next else null; entered = now
    }
    fun poll(now: Long, timeout: Long): Boolean {
        if (!active || target == null || now - entered < timeout.coerceAtLeast(0)) return false
        if (hint == target) return false
        hint = target; consumed = true
        return true
    }
    fun end(now: Long, timeout: Long): Boolean {
        poll(now, timeout)
        val explained = consumed
        cancel()
        return explained
    }
    fun cancel() {
        active = false; target = null; hint = null; entered = 0; consumed = false
    }
}
