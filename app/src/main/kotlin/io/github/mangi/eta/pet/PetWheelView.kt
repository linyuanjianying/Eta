package io.github.mangi.eta.pet

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import io.github.mangi.eta.R
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Native Canvas adaptation of the half-moon component; the Service still owns all business actions. */
internal class PetWheelView(
    context: Context,
    internal val placement: PetWheelPlacement,
    private val labels: List<String>,
    private val action: (Int) -> Unit,
) : View(context) {
    private val density = placement.designDensity
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF8FAFC.toInt()
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
    }
    private val hold = PetWheelHoldState()
    private var selected: Int? = null
    private val emphasis = FloatArray(labels.size)
    private var animator: ValueAnimator? = null
    private var openAnimator: ValueAnimator? = null
    private var hintAnimator: ValueAnimator? = null
    private val reveal = FloatArray(labels.size) { 1f }
    private var hintProgress = 1f
    private var hintOnLeft = false
    private var tracking = false
    private val hole = Path().apply {
        val pet = placement.petBounds
        if (pet == null) addCircle(placement.hub.x, placement.hub.y, placement.clearRadius, Path.Direction.CW)
        else addRect(pet.left, pet.top, pet.right, pet.bottom, Path.Direction.CW)
    }
    private val trackBand = Path().apply {
        val r = placement.arcRadius
        val arc = Path().apply {
            addArc(RectF(placement.hub.x - r, placement.hub.y - r,
                placement.hub.x + r, placement.hub.y + r), placement.arcStart, 150f)
        }
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 44 * density
        }.getFillPath(arc, this)
    }
    // Canvas shadows approximate a 4dp native elevation and remain inside the 30dp geometry envelope.
    private val shadow = RadialGradient(0f, 3 * density, 27 * density,
        intArrayOf(0x55000000, 0x22000000, Color.TRANSPARENT),
        floatArrayOf(0f, .75f, 1f), Shader.TileMode.CLAMP)
    private val icons = iconResources.map { checkNotNull(context.getDrawable(it)).mutate() }
    internal val visibleHint: Int? get() = hold.hint
    private var hintLayout: StaticLayout? = null
    private val hintBounds = RectF()
    private val hintTask = Runnable {
        if (hold.poll(SystemClock.uptimeMillis(), longPressTimeout)) {
            showHint()
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }
    private val longPressTimeout get() = ViewConfiguration.getLongPressTimeout().toLong()
    var onDismiss: () -> Unit = {}

    init { isClickable = true }

    fun beginGesture() {
        removeCallbacks(hintTask)
        hold.begin()
        select(null)
        hideHint()
    }

    /** Non-executing hit-test shared by the pet's original drag stream and direct icon touches. */
    fun point(x: Float, y: Float): Int? {
        val next = if (!x.isFinite() || !y.isFinite() || x < 0 || y < 0 || x >= width || y >= height ||
            placement.protects(x, y)) null
        else PetWheelGeometry.hit(placement.points, x, y, placement.buttonRadius)
        val oldHint = visibleHint
        val now = SystemClock.uptimeMillis()
        // MOVE/UP can beat an overdue timer. Consume that completed hold before changing its target.
        val explained = hold.poll(now, longPressTimeout)
        if (hold.target != next) {
            removeCallbacks(hintTask)
            hold.move(next, now)
            if (hold.active && next != null && visibleHint == null) postDelayed(hintTask, longPressTimeout)
        }
        if (visibleHint != oldHint) {
            if (visibleHint == null) hideHint() else showHint()
        }
        if (explained) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        select(next)
        return next
    }

    fun clearSelection() { point(Float.NaN, Float.NaN) }

    /** True means the hold was for explanation, so neither caller may invoke the action. */
    fun finishGesture(): Boolean {
        removeCallbacks(hintTask)
        val explained = hold.end(SystemClock.uptimeMillis(), longPressTimeout)
        hideHint()
        select(null)
        return explained
    }

    private fun select(next: Int?) {
        if (selected == next) return
        animator?.cancel()
        animator = null
        selected = next
        if (!isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            emphasis.indices.forEach { emphasis[it] = if (it == next) 1f else 0f }
            invalidate()
            return
        }
        val start = emphasis.copyOf()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 110L
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                emphasis.indices.forEach { i -> emphasis[i] = start[i] + ((if (i == next) 1f else 0f) - start[i]) * t }
                invalidate()
            }
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        openAnimator?.cancel()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            reveal.fill(1f)
            invalidate()
            return
        }
        reveal.fill(0f)
        openAnimator = ValueAnimator.ofFloat(0f, 220f + (labels.size - 1) * 20f).apply {
            duration = 220L + (labels.size - 1) * 20L
            interpolator = android.view.animation.LinearInterpolator()
            val easing = DecelerateInterpolator()
            addUpdateListener { a ->
                val elapsed = a.animatedValue as Float
                reveal.indices.forEach { i -> reveal[i] = easing.getInterpolation(((elapsed - i * 20f) / 220f).coerceIn(0f, 1f)) }
                invalidate()
            }
            start()
        }
    }

    /** Clip the entire draw, including any View background/foreground, rather than only onDraw. */
    override fun draw(canvas: Canvas) {
        val saved = canvas.save()
        canvas.clipOutPath(hole)
        super.draw(canvas)
        canvas.restoreToCount(saved)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = 0x26CBD5E1
        canvas.drawPath(trackBand, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density
        paint.color = 0x4DF8FAFC
        canvas.drawPath(trackBand, paint)
        paint.style = Paint.Style.FILL
        hintLayout?.let { layout ->
            val saved = canvas.save()
            canvas.translate((if (hintOnLeft) 1 else -1) * 6 * density * (1 - hintProgress), 0f)
            paint.color = 0xD9262E3D.toInt()
            paint.alpha = (217 * hintProgress).roundToInt()
            canvas.drawRoundRect(hintBounds, hintBounds.height() / 2, hintBounds.height() / 2, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = density
            paint.color = 0x3394A3B8
            paint.alpha = (51 * hintProgress).roundToInt()
            canvas.drawRoundRect(hintBounds, hintBounds.height() / 2, hintBounds.height() / 2, paint)
            paint.style = Paint.Style.FILL
            canvas.translate(hintBounds.left + 12 * density, hintBounds.top + 5 * density)
            textPaint.alpha = (255 * hintProgress).roundToInt()
            layout.draw(canvas)
            canvas.restoreToCount(saved)
        }
        placement.points.forEachIndexed { i, p ->
            val progress = reveal[i]
            if (progress <= 0f) return@forEachIndexed
            val saved = canvas.save()
            canvas.translate(p.x, p.y)
            val scale = .35f + .65f * progress
            canvas.scale(scale, scale)
            paint.style = Paint.Style.FILL
            paint.shader = shadow
            paint.alpha = (255 * progress).roundToInt()
            canvas.drawCircle(0f, 3 * density, 27 * density, paint)
            paint.shader = null
            paint.color = 0xD92B3548.toInt()
            paint.alpha = (217 * progress).roundToInt()
            canvas.drawCircle(0f, 0f, placement.buttonRadius, paint)
            if (emphasis[i] > 0) {
                paint.color = 0xFF38BDF8.toInt()
                paint.alpha = (24 * emphasis[i] * progress).roundToInt()
                canvas.drawCircle(0f, 0f, placement.buttonRadius, paint)
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.2f * density
            paint.color = 0x8038BDF8.toInt()
            paint.alpha = (128 * progress).roundToInt()
            canvas.drawCircle(0f, 0f, placement.buttonRadius - paint.strokeWidth / 2, paint)
            paint.style = Paint.Style.FILL
            val iconSize = (20 * density).roundToInt().coerceAtLeast(1)
            canvas.translate(-iconSize / 2f, -iconSize / 2f)
            icons[i].apply {
                setBounds(0, 0, iconSize, iconSize)
                alpha = (255 * progress).roundToInt()
                draw(canvas)
            }
            canvas.restoreToCount(saved)
        }
        paint.shader = null
        paint.alpha = 255
    }

    private fun showHint() {
        hideHint()
        val i = visibleHint ?: return
        val p = placement.points[i]
        val padding = 8 * density
        val leftEdge = p.x - placement.buttonRadius - padding
        val rightEdge = p.x + placement.buttonRadius + padding
        val availableLeft = leftEdge - padding
        val availableRight = width - padding - rightEdge
        val text = labels[i]
        val wanted = ceil(textPaint.measureText(text)).toInt().coerceAtLeast(1)
        val preferred = if (placement.right) availableLeft else availableRight
        val opposite = if (placement.right) availableRight else availableLeft
        hintOnLeft = if (preferred >= wanted + 24 * density || preferred >= opposite) placement.right else !placement.right
        val available = if (hintOnLeft) availableLeft else availableRight
        val contentWidth = (available - 24 * density).toInt()
        if (contentWidth < 1) return
        val target = minOf(contentWidth, wanted)
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, textPaint, target)
            .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false)
            .setMaxLines(3).setEllipsize(TextUtils.TruncateAt.END).build()
        hintLayout = layout
        val w = target + 24 * density
        val h = layout.height + 10 * density
        val left = if (hintOnLeft) leftEdge - w else rightEdge
        val top = (p.y - h / 2).coerceIn(padding, (height - padding - h).coerceAtLeast(padding))
        hintBounds.set(left, top, left + w, top + h)
        if (!isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            hintProgress = 1f
            invalidate()
            return
        }
        hintProgress = 0f
        hintAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 150L
            interpolator = DecelerateInterpolator()
            addUpdateListener { a -> hintProgress = a.animatedValue as Float; invalidate() }
            start()
        }
        invalidate()
    }

    private fun hideHint() {
        hintAnimator?.cancel()
        hintAnimator = null
        hintLayout = null
        hintProgress = 1f
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { tracking = true; beginGesture(); point(event.x, event.y) }
            MotionEvent.ACTION_MOVE -> if (tracking) point(event.x, event.y)
            MotionEvent.ACTION_UP -> if (tracking) {
                tracking = false
                val hit = point(event.x, event.y)
                val explained = finishGesture()
                if (!explained) {
                    // Service.execute dismisses its actual window before invoking any business callback.
                    if (hit == null) onDismiss() else { performClick(); action(hit) }
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_OUTSIDE -> {
                tracking = false; cancelGesture(); onDismiss()
            }
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }

    private fun cancelGesture() {
        removeCallbacks(hintTask)
        hold.cancel()
        hideHint()
        select(null)
    }
    override fun onDetachedFromWindow() {
        removeCallbacks(hintTask)
        hold.cancel()
        hideHint()
        animator?.cancel()
        openAnimator?.cancel()
        animator = null
        openAnimator = null
        reveal.fill(1f)
        emphasis.fill(0f)
        selected = null
        tracking = false
        super.onDetachedFromWindow()
    }

    companion object {
        // Official Tabler outline vectors, MIT. See third_party/tabler/ for unmodified SVGs and provenance.
        // Index zero remains OPEN_CHAT; an icon is not permission to change the Service's action or label.
        internal val iconResources = listOf(R.drawable.ic_tabler_headphones, R.drawable.ic_tabler_waveform,
            R.drawable.ic_tabler_focus_centered, R.drawable.ic_tabler_cat, R.drawable.ic_tabler_paw_off,
            R.drawable.ic_tabler_moon_stars, R.drawable.ic_tabler_settings)
    }
}
