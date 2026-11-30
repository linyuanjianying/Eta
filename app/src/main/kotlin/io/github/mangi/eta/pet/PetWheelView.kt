package io.github.mangi.eta.pet

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.PI
import kotlin.math.abs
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
        val radius = min(138 * density, min(width - 2 * edge, height / 2 - 26 * density)).coerceAtLeast(0f)
        return (0 until count).map { i ->
            val angle = -PI / 2 + (i + 0.5) * PI / count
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
    private val textPaint = labelPaint(context)
    private val iconPath = Path()
    private var palette = palette(context)
    private var mist: Shader? = null
    private var mistRadius = 0f
    private var glows = emptyList<Shader>()
    private var labelBounds = emptyList<RectF>()
    private var selected: Int? = null
    private var points = emptyList<PetWheelPoint>()
    private val emphasis = FloatArray(labels.size)
    private var selectionAnimator: ValueAnimator? = null
    private var tracking = false
    var onDismiss: () -> Unit = {}

    init { isClickable = true }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        selectionAnimator?.cancel()
        selectionAnimator = null
        selected = null
        emphasis.fill(0f)
        points = PetWheelGeometry.points(w.toFloat(), h.toFloat(), density, right, labels.size)
        updateDrawingGeometry()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        palette = palette(context)
        textPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12.5f, resources.displayMetrics)
        updateDrawingGeometry()
        invalidate()
    }

    private fun updateDrawingGeometry() {
        val hubX = if (right) width - 26 * density else 26 * density
        val hubY = height / 2f
        labelBounds = placeLabels(points, labels.map { textPaint.measureText(it) }, textPaint.fontMetrics.let { it.descent - it.ascent }, density, hubX, hubY)
        mistRadius = mistRadius(points, labelBounds, density, hubX, hubY)
        val fullAt = (72 * density / mistRadius).coerceIn(0f, 1f)
        val fullUntil = ((mistRadius - 66 * density) / mistRadius).coerceIn(fullAt, 1f)
        val fadeAt = ((mistRadius - 32 * density) / mistRadius).coerceIn(fullUntil, 1f)
        mist = if (mistRadius > 0) RadialGradient(hubX, hubY, mistRadius,
            intArrayOf(alpha(palette.mist, 0), alpha(palette.mist, 0), alpha(palette.mist, 230),
                alpha(palette.mist, 230), alpha(palette.mist, 102), alpha(palette.mist, 0)),
            floatArrayOf(0f, 30 * density / mistRadius, fullAt, fullUntil, fadeAt, 1f), Shader.TileMode.CLAMP) else null
        glows = points.map { p ->
            RadialGradient(p.x, p.y, 37 * density,
                intArrayOf(alpha(palette.accent, 65), alpha(palette.accent, 0)),
                floatArrayOf(.55f, 1f), Shader.TileMode.CLAMP)
        }
    }

    private fun select(next: Int?) {
        if (selected == next) return
        selectionAnimator?.cancel()
        selectionAnimator = null
        selected = next
        if (!isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            emphasis.indices.forEach { emphasis[it] = if (it == next) 1f else 0f }
            invalidate()
            return
        }
        val start = emphasis.copyOf()
        selectionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 120L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val progress = animator.animatedValue as Float
                emphasis.indices.forEach { i ->
                    val target = if (i == next) 1f else 0f
                    emphasis[i] = start[i] + (target - start[i]) * progress
                }
                invalidate()
            }
            start()
        }
    }

    fun clearSelection() { select(null) }

    fun point(x: Float, y: Float): Int? {
        val hubX = if (right) width - 26 * density else 26 * density
        val next = if (!x.isFinite() || !y.isFinite() || x < 0 || y < 0 || x >= width || y >= height ||
            hypot(x - hubX, y - height / 2f) < 40 * density) null
        else PetWheelGeometry.hit(points, x, y, 26 * density)
            ?: labelBounds.indexOfFirst { bounds ->
                // Match the capsule, including its rounded ends, rather than the entire sector.
                val radius = bounds.height() / 2
                val nearestX = x.coerceIn(bounds.left + radius, bounds.right - radius)
                hypot(x - nearestX, y - bounds.centerY()) <= radius
            }.takeIf { it >= 0 }
        select(next)
        return next
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        paint.shader = mist
        canvas.drawCircle(if (right) width - 26 * density else 26 * density, height / 2f,
            mistRadius, paint)
        paint.shader = null
        points.forEachIndexed { i, p ->
            val active = emphasis[i]
            if (active > 0) {
                paint.shader = glows[i]
                paint.alpha = (255 * active).toInt()
                canvas.drawCircle(p.x, p.y, 37 * density, paint)
                paint.shader = null
                paint.alpha = 255
            }
            val radius = 26 * density * (1 + .07f * active)
            paint.color = blend(palette.fill, palette.accent, active)
            canvas.drawCircle(p.x, p.y, radius, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = (1 + .35f * active) * density
            paint.color = blend(palette.stroke, palette.accent, active)
            canvas.drawCircle(p.x, p.y, radius - paint.strokeWidth / 2, paint)
            paint.style = Paint.Style.FILL
            drawIcon(canvas, i, p, blend(palette.ink, palette.onAccent, active), 1 + .07f * active)

            val bounds = labelBounds[i]
            val corner = bounds.height() / 2
            if (active > 0) {
                paint.color = alpha(palette.tonal, (255 * active).toInt())
                canvas.drawRoundRect(bounds, corner, corner, paint)
            }
            val dim = if (selected != null && selected != i) .65f else 1f
            textPaint.color = blend(palette.muted, palette.onTonal, active)
            textPaint.alpha = (255 * (dim + (1 - dim) * active)).toInt()
            canvas.drawText(labels[i], bounds.centerX(), bounds.centerY() - (textPaint.ascent() + textPaint.descent()) / 2, textPaint)
        }
    }

    /** Original 24-unit line drawings; icon order deliberately matches the existing actions. */
    private fun drawIcon(canvas: Canvas, index: Int, p: PetWheelPoint, color: Int, scale: Float) {
        canvas.save()
        canvas.translate(p.x - 12 * density * scale, p.y - 12 * density * scale)
        canvas.scale(density * scale, density * scale)
        paint.color = color
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.7f
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        iconPath.reset()
        when (index) {
            0 -> {
                iconPath.moveTo(7f, 18f); iconPath.lineTo(3.5f, 21f); iconPath.lineTo(3.5f, 6f)
                iconPath.quadTo(3.5f, 3.5f, 6f, 3.5f); iconPath.lineTo(18f, 3.5f)
                iconPath.quadTo(20.5f, 3.5f, 20.5f, 6f); iconPath.lineTo(20.5f, 15.5f)
                iconPath.quadTo(20.5f, 18f, 18f, 18f); iconPath.close()
                canvas.drawLine(7.5f, 8.5f, 16.5f, 8.5f, paint)
                canvas.drawLine(7.5f, 12.5f, 13.5f, 12.5f, paint)
            }
            1 -> {
                canvas.drawRoundRect(9f, 3f, 15f, 14.5f, 3f, 3f, paint)
                iconPath.moveTo(5.5f, 11f); iconPath.lineTo(5.5f, 12.5f)
                iconPath.cubicTo(5.5f, 20f, 18.5f, 20f, 18.5f, 12.5f); iconPath.lineTo(18.5f, 11f)
                canvas.drawLine(12f, 18f, 12f, 21f, paint)
                canvas.drawLine(8.5f, 21f, 15.5f, 21f, paint)
            }
            2 -> {
                iconPath.moveTo(8f, 4f); iconPath.lineTo(4f, 4f); iconPath.lineTo(4f, 8f)
                iconPath.moveTo(16f, 4f); iconPath.lineTo(20f, 4f); iconPath.lineTo(20f, 8f)
                iconPath.moveTo(20f, 16f); iconPath.lineTo(20f, 20f); iconPath.lineTo(16f, 20f)
                iconPath.moveTo(8f, 20f); iconPath.lineTo(4f, 20f); iconPath.lineTo(4f, 16f)
                canvas.drawCircle(12f, 12f, 3f, paint)
            }
            3 -> {
                canvas.drawRoundRect(4f, 4f, 20f, 10f, 1.5f, 1.5f, paint)
                canvas.drawRoundRect(4f, 14f, 20f, 20f, 1.5f, 1.5f, paint)
                canvas.drawPoint(7.5f, 7f, paint); canvas.drawPoint(7.5f, 17f, paint)
                canvas.drawLine(13f, 7f, 16.5f, 7f, paint)
                canvas.drawLine(13f, 17f, 16.5f, 17f, paint)
            }
            4 -> {
                iconPath.moveTo(16.5f, 3.5f)
                iconPath.cubicTo(1f, .5f, -.5f, 21f, 13f, 21f)
                iconPath.quadTo(19.5f, 21f, 21f, 15f)
                iconPath.cubicTo(13f, 18f, 9.5f, 8f, 16.5f, 3.5f); iconPath.close()
            }
            5 -> {
                iconPath.moveTo(3f, 9f); iconPath.quadTo(6f, 5f, 10f, 5f)
                iconPath.moveTo(14f, 5.5f); iconPath.quadTo(18f, 6f, 21f, 12f)
                iconPath.quadTo(19.5f, 15f, 17f, 17f)
                iconPath.moveTo(13f, 18.5f); iconPath.quadTo(7f, 20f, 3f, 12f)
                canvas.drawArc(8.5f, 8.5f, 15.5f, 15.5f, 35f, 110f, false, paint)
                canvas.drawLine(3f, 3f, 21f, 21f, paint)
            }
            6 -> {
                for (row in 0..2) {
                    val y = 6f + row * 6f
                    val knob = if (row == 1) 15f else 9f
                    canvas.drawLine(3f, y, knob - 2f, y, paint)
                    canvas.drawLine(knob + 2f, y, 21f, y, paint)
                    canvas.drawCircle(knob, y, 2f, paint)
                }
            }
        }
        canvas.drawPath(iconPath, paint)
        paint.style = Paint.Style.FILL
        canvas.restore()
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

    override fun onDetachedFromWindow() {
        selectionAnimator?.cancel()
        selectionAnimator = null
        emphasis.fill(0f)
        selected = null
        tracking = false
        super.onDetachedFromWindow()
    }

    private data class Palette(val fill: Int, val stroke: Int, val ink: Int, val muted: Int,
        val accent: Int, val onAccent: Int, val tonal: Int, val onTonal: Int, val mist: Int)

    companion object {
        private fun palette(context: Context): Palette = if (
            context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        ) Palette(0xFF232730.toInt(), 0xFF343841.toInt(), 0xFFE6E9F0.toInt(), 0xFF9A9EA9.toInt(),
            0xFF97B1F0.toInt(), 0xFF121C34.toInt(), 0xFF2E3C5F.toInt(), 0xFFD8E1F6.toInt(), 0xFF12151B.toInt())
        else Palette(0xFFFBFCFF.toInt(), 0xFFDCE0E8.toInt(), 0xFF1E232E.toInt(), 0xFF646974.toInt(),
            0xFF4B67B4.toInt(), Color.WHITE, 0xFFDEE8FF.toInt(), 0xFF213262.toInt(), 0xFFEDF1FA.toInt())

        private fun alpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

        private fun blend(start: Int, end: Int, fraction: Float): Int = Color.rgb(
            (Color.red(start) + (Color.red(end) - Color.red(start)) * fraction).toInt(),
            (Color.green(start) + (Color.green(end) - Color.green(start)) * fraction).toInt(),
            (Color.blue(start) + (Color.blue(end) - Color.blue(start)) * fraction).toInt())

        private fun labelPaint(context: Context) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12.5f, context.resources.displayMetrics)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
        }

        private fun mistRadius(points: List<PetWheelPoint>, labels: List<RectF>, density: Float,
            hubX: Float, hubY: Float): Float {
            val buttonReach = points.maxOfOrNull { hypot(it.x - hubX, it.y - hubY) } ?: 0f
            val labelReach = labels.maxOfOrNull { bounds ->
                maxOf(
                    hypot(bounds.left - hubX, bounds.top - hubY),
                    hypot(bounds.right - hubX, bounds.top - hubY),
                    hypot(bounds.left - hubX, bounds.bottom - hubY),
                    hypot(bounds.right - hubX, bounds.bottom - hubY),
                )
            } ?: 0f
            // Keep the 90% mist behind the complete label; fade only in the 66dp outer rim.
            return maxOf(buttonReach + 150 * density, labelReach + 66 * density)
        }

        private fun placeLabels(points: List<PetWheelPoint>, widths: List<Float>, textHeight: Float,
            density: Float, hubX: Float, hubY: Float): List<RectF> {
            val result = List(points.size) { RectF() }
            // Work from the middle out: any collision is resolved outward on that item's own ray.
            points.indices.sortedBy { abs(points[it].y - hubY) }.forEach { i ->
                val p = points[i]
                val radius = hypot(p.x - hubX, p.y - hubY)
                val dx = if (radius > 0) (p.x - hubX) / radius else 1f
                val dy = if (radius > 0) (p.y - hubY) / radius else 0f
                val halfWidth = maxOf(widths[i] / 2 + 10 * density, (textHeight + 12 * density) / 2)
                val halfHeight = (textHeight + 12 * density) / 2
                var distance = radius + 36 * density + halfWidth * abs(dx) + halfHeight * abs(dy)
                // Long translations must also clear the anchored window edge without breaking the ray.
                if (abs(dx) > .001f) distance = maxOf(distance, (halfWidth + 8 * density - 26 * density) / abs(dx))
                fun position() {
                    val x = hubX + dx * distance
                    val y = hubY + dy * distance
                    result[i].set(x - halfWidth, y - halfHeight, x + halfWidth, y + halfHeight)
                }
                position()
                if (abs(dy) > .001f) repeat(points.size) {
                    result.forEachIndexed { j, other ->
                        val bounds = result[i]
                        if (i != j && !other.isEmpty && bounds.left < other.right + 6 * density && bounds.right > other.left - 6 * density &&
                            bounds.top < other.bottom + 6 * density && bounds.bottom > other.top - 6 * density) {
                            distance += (if (dy < 0) bounds.bottom - other.top + 6 * density
                                else other.bottom - bounds.top + 6 * density) / abs(dy)
                            position()
                        }
                    }
                }
            }
            return result
        }

        /** Reserve the labels and the full soft-mist fade rim; the service can fall back to its list. */
        fun requiredSize(context: Context, labels: List<String>): Pair<Int, Int> {
            val metrics = context.resources.displayMetrics
            val density = metrics.density
            val paint = labelPaint(context)
            val initialWidth = 360 * density
            val initialHeight = 420 * density
            val hubX = 26 * density
            val hubY = initialHeight / 2
            val points = PetWheelGeometry.points(initialWidth, initialHeight, density, false, labels.size)
            val bounds = placeLabels(
                points,
                labels.map { paint.measureText(it) },
                paint.fontMetrics.let { it.descent - it.ascent },
                density,
                hubX,
                hubY,
            )
            val outer = mistRadius(points, bounds, density, hubX, hubY)
            // The window encloses the faded circle instead of clipping its glow into a hard edge.
            val width = maxOf(initialWidth, hubX + outer + 8 * density)
            val height = maxOf(initialHeight, 2 * outer + 16 * density)
            return ceil(width).toInt() to ceil(height).toInt()
        }
    }
}
