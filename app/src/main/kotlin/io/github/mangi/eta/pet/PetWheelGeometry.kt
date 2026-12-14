package io.github.mangi.eta.pet

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

internal data class PetWheelPoint(val x: Float, val y: Float)

internal data class PetWheelBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    fun contains(x: Float, y: Float) = x in left..right && y in top..bottom
}

/** The wheel can shift independently of the pet. Protection is always in actual pet coordinates. */
internal data class PetWheelPlacement(
    val left: Int, val top: Int, val width: Int, val height: Int,
    val hub: PetWheelPoint, val orbit: Float, val clearRadius: Float,
    val buttonRadius: Float, val right: Boolean, val points: List<PetWheelPoint>,
    val designDensity: Float, val arcStart: Float,
    // Offset wheels use a padded rectangle around the real body and touch area, not their new hub.
    val petBounds: PetWheelBounds? = null,
) {
    val arcRadius: Float get() = orbit
    fun protects(x: Float, y: Float): Boolean =
        petBounds?.contains(x, y) ?: (hypot(x - hub.x, y - hub.y) <= clearRadius)
}

internal object PetWheelGeometry {
    // Below this the already compact 42dp targets would be narrower than 23dp.
    private const val MIN_SCALE = .55f
    private val origin = PetWheelPoint(0f, 0f)

    private enum class Facing(val arcStart: Float) {
        RIGHT(-75f), LEFT(105f), DOWN(15f), UP(195f);

        fun offset(x: Float, y: Float) = when (this) {
            RIGHT -> PetWheelPoint(x, y)
            LEFT -> PetWheelPoint(-x, y)
            DOWN -> PetWheelPoint(y, x)
            UP -> PetWheelPoint(y, -x)
        }
    }

    fun points(center: PetWheelPoint, radius: Float, right: Boolean, count: Int): List<PetWheelPoint> =
        points(center, radius, if (right) Facing.LEFT else Facing.RIGHT, count)

    private fun points(center: PetWheelPoint, radius: Float, facing: Facing, count: Int): List<PetWheelPoint> {
        if (count <= 0 || !center.x.isFinite() || !center.y.isFinite() || !radius.isFinite() || radius < 0) return emptyList()
        return (0 until count).map { i ->
            // Production has seven fixed Tabler actions; retain the generic helper for other counts.
            val angle = if (count == 7) (-75 + i * 25) * PI / 180
                else -PI / 2 + (i + .5) * PI / count
            val offset = facing.offset(cos(angle).toFloat() * radius, sin(angle).toFloat() * radius)
            PetWheelPoint(center.x + offset.x, center.y + offset.y)
        }
    }

    fun fit(left: Int, top: Int, right: Int, bottom: Int, petX: Float, petY: Float,
        petHalfWidth: Float, petHalfHeight: Float, density: Float, rightEdge: Boolean, count: Int): PetWheelPlacement? {
        if (count !in 1..20 || right <= left || bottom <= top ||
            listOf(petX, petY, petHalfWidth, petHalfHeight, density).any { !it.isFinite() } ||
            density <= 0 || petHalfWidth < 0 || petHalfHeight < 0 ||
            petX !in left.toFloat()..right.toFloat() || petY !in top.toFloat()..bottom.toFloat()) return null
        val fixed = count == 7
        val button = (if (fixed) 21 else 26) * density
        val padding = (if (fixed) 30 else 36) * density // entire circle/shadow and round track caps
        val gap = 12 * density
        val clear = hypot(petHalfWidth, petHalfHeight) + gap
        if (!clear.isFinite()) return null
        val preferred = if (rightEdge) Facing.LEFT else Facing.RIGHT
        val spacingRadius = (2 * button + 8 * density) / (2 * sin(PI / (2 * count)).toFloat())
        val minimum = if (fixed) 120 * density else maxOf(spacingRadius, clear + 50 * density)
        val vertical = min(petY - top, bottom - petY) - padding - 1f
        val inward = (if (rightEdge) petX - left else right - petX) - padding - 1f
        val available = min(vertical, inward)
        if (available >= minimum && (!fixed || clear + padding <= minimum)) {
            // Keep the original size, position and pet-centered cutout whenever they already fit.
            val orbit = if (fixed) minimum else maxOf(156 * density, minimum).coerceAtMost(available)
            val extent = orbit + padding
            val windowTop = floor(petY - extent).toInt().coerceAtLeast(top)
            val windowBottom = ceil(petY + extent).toInt().coerceAtMost(bottom)
            val hub = PetWheelPoint(petX - left, petY - windowTop)
            val points = points(hub, orbit, preferred, count)
            if (points.all { it.x - padding >= 0 && it.x + padding <= right - left &&
                    it.y - padding >= 0 && it.y + padding <= windowBottom - windowTop }) {
                return PetWheelPlacement(left, windowTop, right - left, windowBottom - windowTop,
                    hub, orbit, clear, button, rightEdge, points, density, preferred.arcStart)
            }
        }

        val viewport = PetWheelBounds(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
        val pet = PetWheelBounds(petX - petHalfWidth - gap, petY - petHalfHeight - gap,
            petX + petHalfWidth + gap, petY + petHalfHeight + gap)
        val orbit = if (fixed) minimum else maxOf(156 * density, spacingRadius)
        val adjusted = fitOutsidePet(viewport, pet, PetWheelPoint(petX, petY), preferred, orbit, padding, count)
            ?: return null
        val windowTop = floor(adjusted.hub.y + adjusted.envelope.top * adjusted.scale).toInt().coerceAtLeast(top)
        val windowBottom = ceil(adjusted.hub.y + adjusted.envelope.bottom * adjusted.scale).toInt().coerceAtMost(bottom)
        val hub = PetWheelPoint(adjusted.hub.x - left, adjusted.hub.y - windowTop)
        val facing = adjusted.facing
        return PetWheelPlacement(left, windowTop, right - left, windowBottom - windowTop,
            hub, orbit * adjusted.scale, clear, button * adjusted.scale,
            when (facing) { Facing.LEFT -> true; Facing.RIGHT -> false; else -> rightEdge },
            points(hub, orbit * adjusted.scale, facing, count), density * adjusted.scale, facing.arcStart,
            PetWheelBounds(pet.left - left, pet.top - windowTop, pet.right - left, pet.bottom - windowTop))
    }

    private data class Candidate(val hub: PetWheelPoint, val facing: Facing, val scale: Float,
        val envelope: PetWheelBounds, val distance: Float)

    private fun fitOutsidePet(viewport: PetWheelBounds, pet: PetWheelBounds, anchor: PetWheelPoint,
        preferred: Facing, orbit: Float, padding: Float, count: Int): Candidate? {
        if (!orbit.isFinite() || orbit <= 0f) return null
        // These strips cover all places an axis-aligned arc envelope can fit without crossing the pet.
        val rooms = listOf(
            viewport.copy(right = pet.left.coerceIn(viewport.left, viewport.right)),
            viewport.copy(left = pet.right.coerceIn(viewport.left, viewport.right)),
            viewport.copy(bottom = pet.top.coerceIn(viewport.top, viewport.bottom)),
            viewport.copy(top = pet.bottom.coerceIn(viewport.top, viewport.bottom)),
        )
        val opposite = if (preferred == Facing.LEFT) Facing.RIGHT else Facing.LEFT
        var best: Candidate? = null
        for (facing in listOf(preferred, opposite, Facing.DOWN, Facing.UP)) {
            // Include the guide track's two endpoints and apex, even for a non-production action count.
            val offsets = points(origin, orbit, facing, 7) + points(origin, orbit, facing, count)
            val envelope = PetWheelBounds(offsets.minOf { it.x } - padding, offsets.minOf { it.y } - padding,
                offsets.maxOf { it.x } + padding, offsets.maxOf { it.y } + padding)
            for (room in rooms) {
                // Leave rounding slack for integer WindowManager coordinates and shadow antialiasing.
                val scale = minOf(1f, (room.width - 4f) / envelope.width, (room.height - 4f) / envelope.height)
                if (scale < MIN_SCALE || !scale.isFinite() || (best != null && scale < best.scale)) continue
                val x = anchor.x.coerceIn(room.left + 1f - envelope.left * scale, room.right - 1f - envelope.right * scale)
                val y = anchor.y.coerceIn(room.top + 1f - envelope.top * scale, room.bottom - 1f - envelope.bottom * scale)
                val distance = hypot(x - anchor.x, y - anchor.y)
                if (best == null || scale > best.scale || distance < best.distance) {
                    best = Candidate(PetWheelPoint(x, y), facing, scale, envelope, distance)
                }
            }
        }
        return best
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
