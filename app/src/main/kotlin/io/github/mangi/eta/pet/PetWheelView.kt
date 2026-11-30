package io.github.mangi.eta.pet

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

internal data class PetWheelPoint(val x: Float, val y: Float)
internal object PetWheelGeometry {
    fun points(width: Float, height: Float, density: Float, right: Boolean, count: Int): List<PetWheelPoint> {
        if (count <= 0 || !width.isFinite() || !height.isFinite() || !density.isFinite() ||
            width <= 0 || height <= 0 || density <= 0) return emptyList()
        val edge = min(26 * density, width / 2)
        val centerX = if (right) width - edge else edge
        val radius = min(106 * density, min(width - 2 * edge, height / 2 - 26 * density)).coerceAtLeast(0f)
        return (0 until count).map { i ->
            val angle = Math.toRadians(if (count == 1) 0.0 else -90.0 + 180.0 * i / (count - 1))
            PetWheelPoint(centerX + (if (right) -1 else 1) * cos(angle).toFloat() * radius, height / 2 + sin(angle).toFloat() * radius)
        }
    }
    fun hit(points: List<PetWheelPoint>, x: Float, y: Float, radius: Float): Int? {
        if (!x.isFinite() || !y.isFinite() || !radius.isFinite() || radius < 0) return null
        // A nearest button is not necessarily a hit: gaps, the hub and empty space cancel.
        return points.indices.filter { points[it].x.isFinite() && points[it].y.isFinite() }
            .minByOrNull { hypot(points[it].x - x, points[it].y - y) }?.takeIf {
                hypot(points[it].x - x, points[it].y - y) <= radius
            }
    }
}

/** Mirrored inward semicircle; service supplies an accessible scroll-list fallback. */
internal class PetWheelView(context: Context, private val right: Boolean, private val labels: List<String>, private val action: (Int) -> Unit) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var selected: Int? = null
    private var points = emptyList<PetWheelPoint>()
    private var tracking = false
    var onDismiss: () -> Unit = {}

    init { isClickable = true }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        points = PetWheelGeometry.points(w.toFloat(), h.toFloat(), density, right, labels.size)
        clearSelection()
    }
    fun clearSelection() {
        if (selected != null) { selected = null; invalidate() }
    }
    fun point(x: Float, y: Float): Int? {
        val hubX = if (right) width - 26 * density else 26 * density
        val next = if (x < 0 || y < 0 || x >= width || y >= height ||
            hypot(x - hubX, y - height / 2f) < 40 * density) null
        else PetWheelGeometry.hit(points, x, y, 26 * density)
        if (selected != next) { selected = next; invalidate() }
        return next
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.color = Color.argb(238, 30, 34, 48)
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 24 * density, 24 * density, paint)
        points.forEachIndexed { i, p ->
            paint.color = if (selected == i) Color.rgb(130, 160, 255) else Color.rgb(64, 75, 104)
            canvas.drawCircle(p.x, p.y, (if (selected == i) 24 else 21) * density, paint)
            paint.color = Color.WHITE; paint.textSize = 13 * density; paint.textAlign = Paint.Align.CENTER
            canvas.drawText((i + 1).toString(), p.x, p.y - (paint.ascent() + paint.descent()) / 2, paint)
            paint.textSize = 12 * resources.displayMetrics.scaledDensity
            paint.color = if (selected == i) Color.rgb(173, 194, 255) else Color.WHITE
            paint.textAlign = if (right) Paint.Align.RIGHT else Paint.Align.LEFT
            canvas.drawText(labels[i], p.x + (if (right) -30 else 30) * density, p.y - (paint.ascent() + paint.descent()) / 2, paint)
        }
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { tracking = true; point(event.x, event.y) }
            MotionEvent.ACTION_MOVE -> if (tracking) point(event.x, event.y)
            MotionEvent.ACTION_UP -> if (tracking) {
                tracking = false
                val hit = point(event.x, event.y)
                clearSelection()
                if (hit == null) onDismiss() else { performClick(); action(hit) }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                tracking = false; clearSelection(); onDismiss()
            }
            MotionEvent.ACTION_OUTSIDE -> { tracking = false; clearSelection(); onDismiss() }
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }

    companion object {
        /** Include actual sp label widths before deciding whether a wheel fits at all. */
        fun requiredSize(context: Context, labels: List<String>): Pair<Int, Int> {
            val metrics = context.resources.displayMetrics
            val labelPaint = Paint().apply { textSize = 12 * metrics.scaledDensity }
            val labelWidth = labels.maxOfOrNull { labelPaint.measureText(it) } ?: 0f
            val width = maxOf(300 * metrics.density, (26 + 106 + 30 + 12) * metrics.density + labelWidth)
            return ceil(width).toInt() to ceil(300 * metrics.density).toInt()
        }
    }
}
