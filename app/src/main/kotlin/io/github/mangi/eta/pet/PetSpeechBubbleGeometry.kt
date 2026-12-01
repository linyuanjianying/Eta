package io.github.mangi.eta.pet

import android.graphics.Rect
import kotlin.math.roundToInt

internal enum class PetSpeechTailSide { TOP, BOTTOM, LEFT, RIGHT }

/** Screen-space placement; the tail coordinates are window-local pixels. */
internal data class PetSpeechBubblePlacement(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val tailSide: PetSpeechTailSide,
    val tailX: Float,
    val tailY: Float,
) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height
}

/** Same physical pixel coordinate space as the sprite overlay and its safe insets. */
internal object PetSpeechBubbleGeometry {
    const val MAX_WIDTH_DP = 220
    const val GAP_DP = 5
    const val TAIL_DP = 8

    fun maxWidthPx(density: Float, availableWidth: Int): Int =
        (MAX_WIDTH_DP * density).roundToInt().coerceAtLeast(1).coerceAtMost(availableWidth.coerceAtLeast(1))

    fun place(
        available: Rect,
        body: Rect,
        bubbleWidth: Int,
        bubbleHeight: Int,
        gapPx: Int,
        protectedArea: Rect = body,
    ): PetSpeechBubblePlacement? {
        if (available.isEmpty || body.isEmpty || !Rect.intersects(body, available) ||
            bubbleWidth !in 1..available.width() || bubbleHeight !in 1..available.height()
        ) return null

        val pet = Rect(body).apply { union(protectedArea) }
        val bodyX = body.exactCenterX()
        val bodyY = body.exactCenterY()
        val w = bubbleWidth
        val h = bubbleHeight
        val gap = gapPx.coerceAtLeast(0)
        val maxX = available.right - w
        val maxY = available.bottom - h
        // Prefer the inward diagonal. Near the status bar, turn the diagonal down instead.
        val above = (bodyY - h * .72f).roundToInt()
        val sideY = (if (above >= available.top) above else (bodyY - h * .18f).roundToInt())
            .coerceIn(available.top, maxY)
        val verticalX = (bodyX - w / 2f).roundToInt().coerceIn(available.left, maxX)

        fun placement(side: PetSpeechTailSide, x: Int, y: Int): PetSpeechBubblePlacement? {
            if (x !in available.left..maxX || y !in available.top..maxY) return null
            return PetSpeechBubblePlacement(x, y, w, h, side,
                (bodyX - x).coerceIn(0f, w.toFloat()), (bodyY - y).coerceIn(0f, h.toFloat()))
        }
        fun onRight() = placement(PetSpeechTailSide.LEFT, pet.right + gap, sideY)
        fun onLeft() = placement(PetSpeechTailSide.RIGHT, pet.left - gap - w, sideY)
        val inward = if (bodyX < available.exactCenterX()) onRight() else onLeft()
        if (inward != null) return inward
        // Narrow screens/large sprites: fall back to a non-overlapping vertical card.
        return placement(PetSpeechTailSide.BOTTOM, verticalX, pet.top - gap - h)
            ?: placement(PetSpeechTailSide.TOP, verticalX, pet.bottom + gap)
            ?: if (bodyX < available.exactCenterX()) onLeft() else onRight()
    }
}
