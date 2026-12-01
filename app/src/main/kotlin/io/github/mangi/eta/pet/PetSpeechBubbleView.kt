package io.github.mangi.eta.pet

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.text.LineBreaker
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.graphics.withTranslation
import io.github.mangi.eta.R
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/** Bounded native card; rendering never measures or lays out the pet itself. */
internal class PetSpeechBubbleView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
        color = INK
    }
    private val shapePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = INK
        style = Paint.Style.STROKE
        strokeWidth = px(2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val decorationPaint = Paint(outlinePaint).apply { strokeWidth = px(1.4f) }
    private val outline = Path()
    private val tailOutline = Path()
    private val decorations = Path()
    private var outlineDirty = true
    private val rect = RectF()
    // Motifs live in these fixed-dp gutters, never in the text/progress area.
    private val horizontalPadding = dp(18)
    private val topPadding = dp(22)
    private val bottomPadding = dp(18)
    private val tail = dp(PetSpeechBubbleGeometry.TAIL_DP)
    private val edgeInset = dp(5)
    private val barHeight = dp(3)
    private val barGap = dp(5)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var current: PetSpeechBubble? = null
    private var pressedSerial: Long? = null
    private var downX = 0f
    private var downY = 0f
    private var copy = Copy("")
    private var layouts: List<StaticLayout> = emptyList()
    private var showProgress = false
    private var percent: Int? = null
    private var phase = .5f
    private var progressAnimator: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    fun preparePopupPivot() {
        pivotX = measuredWidth - edgeInset - px(4f)
        pivotY = measuredHeight - edgeInset.toFloat()
    }

    fun bind(next: PetSpeechBubble) {
        if (current?.serial != next.serial) disarm()
        current = next
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        copy = content(next)
        percent = next.progress?.displayPercent
        contentDescription = if (copy.detail == null) copy.message else "${copy.message}\n${copy.detail}"
        requestLayout()
        invalidate()
    }

    @Suppress("UNUSED_PARAMETER")
    fun setPlacement(side: PetSpeechTailSide, x: Float, y: Float) {
        // Window placement remains pet-aware; the illustrated tail stays anchored at lower-right.
    }

    fun deactivate() {
        current = null
        disarm()
        isClickable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        updateProgressAnimation()
    }

    fun textLineCount(): Int = layouts.sumOf { it.lineCount }
    fun renderedText(): String = contentDescription?.toString().orEmpty()
    fun visibleProgressText(): String? = layouts.getOrNull(1)?.text?.toString()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxWidth = PetSpeechBubbleGeometry.maxWidthPx(density, specLimit(widthMeasureSpec))
        val reservedWidth = (horizontalPadding + edgeInset) * 2
        val desired = ceil(maxOf(Layout.getDesiredWidth(copy.message, textPaint),
            copy.detail?.let { Layout.getDesiredWidth(it, textPaint) } ?: 0f)).toInt()
        val width = resolveSize((desired + reservedWidth).coerceIn(min(dp(92), maxWidth), maxWidth), widthMeasureSpec)
        val textWidth = width - reservedWidth
        val baseHeight = topPadding + bottomPadding + edgeInset * 2 + tail
        val maxHeight = specLimit(heightMeasureSpec)
        layouts = emptyList()
        showProgress = false
        if (textWidth >= dp(20)) {
            // Reserve at least one line for the status/percentage/action; a long title may not consume it.
            for (lines in MAX_TEXT_LINES downTo 1) {
                val detail = copy.detail
                val parts = if (detail == null) listOf(makeLayout(copy.message, textWidth, lines))
                else if (lines == 1) listOf(makeLayout(detail, textWidth, 1))
                else {
                    val title = makeLayout(copy.message, textWidth, min(2, lines - 1))
                    listOf(title, makeLayout(detail, textWidth, lines - title.lineCount))
                }
                val contentHeight = baseHeight + parts.sumOf { it.height }
                if (contentHeight <= maxHeight) {
                    layouts = parts
                    showProgress = copy.progress && contentHeight + barGap + barHeight <= maxHeight
                    val height = contentHeight + if (showProgress) barGap + barHeight else 0
                    setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
                    updateProgressAnimation()
                    return
                }
            }
        }
        // No safe size for a readable bubble, rather than overlap or cover the sprite.
        setMeasuredDimension(width, 0)
        updateProgressAnimation()
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); updateProgressAnimation() }
    override fun onDetachedFromWindow() {
        disarm()
        progressAnimator?.cancel(); progressAnimator = null
        super.onDetachedFromWindow()
    }

    private fun updateProgressAnimation() {
        if (current != null && isAttachedToWindow && showProgress && percent == null && ValueAnimator.areAnimatorsEnabled()) {
            if (progressAnimator != null) return
            progressAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1300L; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
                addUpdateListener { phase = it.animatedFraction; invalidate() }
                start()
            }
        } else {
            progressAnimator?.cancel(); progressAnimator = null
            phase = .5f
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        outlineDirty = true
    }

    override fun onDraw(canvas: Canvas) {
        if (layouts.isEmpty()) return
        if (outlineDirty) {
            buildOutline()
            outlineDirty = false
        }
        shapePaint.style = Paint.Style.FILL
        // The illustration stays white/charcoal in both themes, including important tasks.
        shapePaint.color = Color.WHITE
        shapePaint.setShadowLayer(px(2f), 0f, px(1f), Color.argb(20, 0, 0, 0))
        canvas.drawPath(outline, shapePaint)
        shapePaint.clearShadowLayer()
        canvas.drawPath(outline, outlinePaint)
        drawDecorations(canvas)

        val textLeft = rect.centerX() - layouts.first().width / 2f
        canvas.withTranslation(textLeft, rect.top + topPadding) {
            for (layout in layouts) {
                layout.draw(this)
                translate(0f, layout.height.toFloat())
            }
        }
        if (showProgress) {
            val left = textLeft
            val right = left + layouts.first().width
            val bottom = rect.bottom - bottomPadding
            shapePaint.color = INK
            shapePaint.alpha = 52
            val radius = barHeight / 2f
            canvas.drawRoundRect(left, bottom - barHeight, right, bottom, radius, radius, shapePaint)
            shapePaint.alpha = 255
            val ratio = percent?.div(100f)
            val span = right - left
            val fillLeft = if (ratio == null) left + span * .72f * phase else left
            val fillRight = if (ratio == null) fillLeft + span * .28f else left + span * ratio
            canvas.drawRoundRect(fillLeft, bottom - barHeight, fillRight, bottom, radius, radius, shapePaint)
        }
    }

    private fun buildOutline() {
        rect.set(edgeInset.toFloat(), edgeInset.toFloat(), width.toFloat() - edgeInset,
            height.toFloat() - edgeInset - tail)
        val l = rect.left; val t = rect.top; val r = rect.right; val b = rect.bottom
        val w = rect.width(); val h = rect.height()
        val shoulder = min(px(21f), w * .23f)
        val bow = min(px(6f), h * .12f)
        // Broad, slightly uneven cubic shoulders follow the hand-drawn reference rather
        // than scaling its ornamentation or reducing the silhouette to rounded corners.
        outline.reset()
        outline.moveTo(l + shoulder, t + bow)
        outline.cubicTo(l + w * .28f, t - bow * .35f, r - w * .29f, t - bow * .30f, r - shoulder, t + bow * 1.1f)
        outline.cubicTo(r, t + h * .22f, r - px(1f), b - h * .22f, r - shoulder * .65f, b - bow)
        outline.cubicTo(r - w * .28f, b + bow * .30f, l + w * .29f, b + bow * .24f, l + shoulder, b - bow * .9f)
        outline.cubicTo(l - px(1f), b - h * .22f, l - px(2f), t + h * .24f, l + shoulder, t + bow)
        outline.close()

        // Fixed lower-right flick (including its width and depth) follows the SVG's gesture.
        // Its attachment overlaps the body so the union has one continuous 2 dp contour.
        tailOutline.reset()
        tailOutline.moveTo(r - px(37f), b - px(3f))
        tailOutline.cubicTo(r - px(31f), b - px(2f), r - px(28f), b + px(2f), r - px(22f), b + px(5f))
        tailOutline.cubicTo(r - px(14f), b + px(9f), r - px(7f), b + tail, r - px(4f), b + tail)
        tailOutline.cubicTo(r - px(12f), b + tail, r - px(22f), b + px(5f), r - px(29f), b + px(2f))
        tailOutline.cubicTo(r - px(33f), b, r - px(36f), b - px(1f), r - px(37f), b - px(3f))
        tailOutline.close()
        outline.op(tailOutline, Path.Op.UNION)
    }

    private fun drawDecorations(canvas: Canvas) {
        val l = rect.left; val t = rect.top; val r = rect.right; val b = rect.bottom
        decorations.reset()
        // Hollow four-point star, plus a tiny dot and open ring in the upper-left gutter.
        val cx = l + px(16f); val cy = t + px(12f)
        decorations.moveTo(cx, cy - px(5f))
        decorations.quadTo(cx + px(1f), cy - px(1f), cx + px(4.5f), cy)
        decorations.quadTo(cx + px(1f), cy + px(1f), cx, cy + px(5f))
        decorations.quadTo(cx - px(1f), cy + px(1f), cx - px(4.5f), cy)
        decorations.quadTo(cx - px(1f), cy - px(1f), cx, cy - px(5f))
        decorations.close()
        val waveX = r - px(31f); val waveY = t + px(11f)
        decorations.moveTo(waveX, waveY)
        decorations.cubicTo(waveX + px(2f), waveY - px(2.5f), waveX + px(4f), waveY - px(2.5f), waveX + px(6f), waveY)
        decorations.cubicTo(waveX + px(8f), waveY + px(2.5f), waveX + px(11f), waveY + px(2.5f), waveX + px(14f), waveY)
        // Two separate, asymmetric arcs stay tucked into the lower-left gutter as text grows.
        decorations.moveTo(l + px(10f), b - px(14f))
        decorations.cubicTo(l + px(15f), b - px(16f), l + px(21f), b - px(14f), l + px(25f), b - px(11f))
        decorations.moveTo(l + px(11f), b - px(10f))
        decorations.cubicTo(l + px(15f), b - px(12f), l + px(20f), b - px(10f), l + px(23f), b - px(7f))
        canvas.drawPath(decorations, decorationPaint)
        canvas.drawCircle(l + px(31f), t + px(13f), px(1.9f), decorationPaint)
        shapePaint.color = INK
        canvas.drawCircle(l + px(25f), t + px(10f), px(.9f), shapePaint)
        canvas.drawCircle(r - px(12f), t + px(13f), px(.9f), shapePaint)
        canvas.drawCircle(r - px(7f), t + px(17f), px(.9f), shapePaint)
    }

    // Call performClick synchronously on UP. A replacement between DOWN and UP
    // cancels the old press; it cannot route the user to the newly arrived task.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressedSerial = current?.serial ?: return false
                downX = event.rawX; downY = event.rawY; isPressed = true
            }
            MotionEvent.ACTION_MOVE -> if (moved(event)) disarm()
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> disarm()
            MotionEvent.ACTION_UP -> {
                val click = pressedSerial != null && pressedSerial == current?.serial && !moved(event) &&
                    event.x >= 0 && event.x < width && event.y >= 0 && event.y < height
                disarm()
                if (click) performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean = current != null && super.performClick()

    private fun moved(event: MotionEvent): Boolean = kotlin.math.hypot(event.rawX - downX, event.rawY - downY) > slop
    private fun disarm() { pressedSerial = null; isPressed = false }

    private fun content(bubble: PetSpeechBubble): Copy {
        val name = bubble.taskName.orEmpty()
        val action = { context.getString(R.string.pet_speech_open_result) }
        return when (bubble.kind) {
            PetSpeechKind.START -> Copy(context.getString(R.string.pet_speech_started, name))
            PetSpeechKind.COMPLETE -> Copy(context.getString(R.string.pet_speech_completed, name), action())
            PetSpeechKind.ERROR -> Copy(context.getString(R.string.pet_speech_error, name), action())
            PetSpeechKind.CONFIRMATION -> Copy(context.getString(R.string.pet_speech_confirmation, name), action())
            PetSpeechKind.QUERY, PetSpeechKind.PROGRESS -> Copy(context.getString(R.string.pet_speech_query_task, name),
                progressText(bubble), progress = true)
            PetSpeechKind.IDLE -> Copy(context.getString(when (bubble.idlePhraseIndex) {
                0 -> R.string.pet_speech_idle_0
                1 -> R.string.pet_speech_idle_1
                2 -> R.string.pet_speech_idle_2
                else -> R.string.pet_speech_idle_3
            }))
        }
    }

    private fun progressText(bubble: PetSpeechBubble): String {
        val progress = bubble.progress
        val stage = context.getString(when (bubble.stage) {
            PetSpeechStage.SHELL -> R.string.pet_speech_stage_shell
            PetSpeechStage.WEB -> R.string.pet_speech_stage_web
            PetSpeechStage.IMAGE -> R.string.pet_speech_stage_image
            PetSpeechStage.SUBAGENT -> R.string.pet_speech_stage_subagent
            PetSpeechStage.COMPACTING -> R.string.pet_speech_stage_compacting
            PetSpeechStage.WRITING -> R.string.pet_speech_stage_writing
            PetSpeechStage.WAITING -> R.string.pet_speech_stage_waiting
            PetSpeechStage.TOOL -> R.string.pet_speech_stage_tool
            PetSpeechStage.THINKING, null -> R.string.pet_speech_stage_thinking
        })
        return when {
            progress?.totalSteps != null && progress.currentStep != null -> context.getString(
                R.string.pet_speech_progress_known, progress.currentStep, progress.totalSteps, checkNotNull(progress.displayPercent),
            ) + "\n" + stage
            progress?.displayPercent != null -> context.getString(R.string.pet_speech_progress_percent, progress.displayPercent, stage)
            progress?.currentStep != null -> context.getString(R.string.pet_speech_progress_step, progress.currentStep, stage)
            else -> context.getString(R.string.pet_speech_progress_unknown, stage)
        }
    }

    private fun makeLayout(text: String, width: Int, lines: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(true)
            .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE).build()

    private fun specLimit(spec: Int) = if (MeasureSpec.getMode(spec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else MeasureSpec.getSize(spec)
    private fun dp(value: Int): Int = (value * density).roundToInt().coerceAtLeast(1)
    private fun px(value: Float): Float = value * density
    private data class Copy(val message: String, val detail: String? = null, val progress: Boolean = false)

    companion object {
        const val MAX_TEXT_LINES = 4
        private const val INK = 0xff2b2b2b.toInt()
    }
}
