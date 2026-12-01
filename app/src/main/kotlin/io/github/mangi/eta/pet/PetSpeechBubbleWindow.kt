package io.github.mangi.eta.pet

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.roundToInt

/** Main-thread owner of one independent speech window. The sprite's LayoutParams never enter here. */
internal class PetSpeechBubbleWindow(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onClick: (PetSpeechBubble) -> Unit,
) {
    private var root: PetSpeechBubbleView? = null
    private var params: WindowManager.LayoutParams? = null
    private var bound: PetSpeechBubble? = null
    private var placement: PetSpeechBubblePlacement? = null
    private var fading = false
    private var popupAnimator: ValueAnimator? = null

    fun render(next: PetSpeechBubble, available: Rect, body: Rect, protectedArea: Rect = body): Boolean {
        val old = root
        val view = old ?: PetSpeechBubbleView(context).apply {
            setOnClickListener { bound?.takeIf { SystemClock.elapsedRealtime() < it.until }?.let(onClick) }
        }
        val changed = bound != next
        val newMessage = bound?.serial != next.serial
        if (changed) view.bind(next)
        val density = context.resources.displayMetrics.density
        view.measure(
            View.MeasureSpec.makeMeasureSpec(PetSpeechBubbleGeometry.maxWidthPx(density, available.width()), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(available.height().coerceAtLeast(0), View.MeasureSpec.AT_MOST),
        )
        val nextPlacement = PetSpeechBubbleGeometry.place(available, body, view.measuredWidth, view.measuredHeight,
            (PetSpeechBubbleGeometry.GAP_DP * density).roundToInt(), protectedArea) ?: run {
            hide(immediate = true)
            return false
        }
        view.setPlacement(nextPlacement.tailSide, nextPlacement.tailX, nextPlacement.tailY)
        if (newMessage) {
            popupAnimator?.cancel()
            view.animate().cancel()
            view.preparePopupPivot()
            if (ValueAnimator.areAnimatorsEnabled()) {
                view.alpha = 0f; view.scaleX = .7f; view.scaleY = .7f
            }
        }
        val layout = params ?: layoutParams(nextPlacement)
        val added = runCatching {
            if (old == null) windowManager.addView(view, layout)
            else if (placement != nextPlacement) {
                layout.x = nextPlacement.left; layout.y = nextPlacement.top
                layout.width = nextPlacement.width; layout.height = nextPlacement.height
                windowManager.updateViewLayout(view, layout)
            }
        }.isSuccess
        if (!added) {
            root = view // addView may have allocated a root before failing.
            detach(view)
            return false
        }
        bound = next; root = view; params = layout; placement = nextPlacement; fading = false
        if (newMessage) {
            if (ValueAnimator.areAnimatorsEnabled()) {
                popupAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 280L
                    interpolator = android.view.animation.LinearInterpolator()
                    addUpdateListener {
                        val fraction = it.animatedValue as Float
                        val scale = if (fraction < .72f) {
                            val t = fraction / .72f
                            .7f + .34f * (1f - (1f - t) * (1f - t))
                        } else {
                            val t = (fraction - .72f) / .28f
                            1.04f - .04f * t * t * (3f - 2f * t)
                        }
                        view.scaleX = scale; view.scaleY = scale
                        view.alpha = (fraction / .43f).coerceAtMost(1f)
                    }
                    start()
                }
            } else {
                view.alpha = 1f; view.scaleX = 1f; view.scaleY = 1f
            }
        }
        return true
    }

    fun hide(immediate: Boolean) {
        val view = root ?: return
        popupAnimator?.cancel(); popupAnimator = null
        bound = null
        if (immediate || !view.isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            detach(view)
        } else if (!fading) {
            fading = true
            view.deactivate()
            view.animate().cancel()
            view.animate().alpha(0f).scaleX(.94f).scaleY(.94f).setDuration(130L).withEndAction {
                if (root === view && fading) detach(view)
            }.start()
        }
    }

    private fun detach(view: PetSpeechBubbleView) {
        popupAnimator?.cancel(); popupAnimator = null
        root = null; bound = null; params = null; placement = null; fading = false
        view.animate().cancel()
        view.deactivate()
        runCatching { windowManager.removeViewImmediate(view) }
    }

    @SuppressLint("RtlHardcoded") // Physical screen x is measured from the left even in RTL.
    private fun layoutParams(place: PetSpeechBubblePlacement) = WindowManager.LayoutParams(
        place.width, place.height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        x = place.left; y = place.top
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
}
