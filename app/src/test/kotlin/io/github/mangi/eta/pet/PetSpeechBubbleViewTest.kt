package io.github.mangi.eta.pet

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.content.res.Configuration
import android.view.View
import io.github.mangi.eta.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w1080dp-h1920dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PetSpeechBubbleViewTest {
    @Test
    fun `long title is ellipsized at four lines and width stays at 220 dp`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        try {
            val view = PetSpeechBubbleView(activity)
            view.bind(bubble(name = "Long task ".repeat(80)))
            val max = (220 * activity.resources.displayMetrics.density).toInt()
            view.measure(
                View.MeasureSpec.makeMeasureSpec(max, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST),
            )
            assertTrue(view.measuredWidth <= max)
            assertTrue(view.measuredHeight > 0)
            assertTrue(view.textLineCount() in 1..PetSpeechBubbleView.MAX_TEXT_LINES)
            assertTrue(view.renderedText().contains(activity.getString(R.string.pet_speech_started, "Long task ".repeat(80))))
        } finally { activity.finish() }
    }

    @Test
    fun `hand drawn silhouette stays white and charcoal in light and dark themes`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        try {
            val view = PetSpeechBubbleView(activity)
            view.bind(bubble(name = "Build", serial = 1).copy(important = true, kind = PetSpeechKind.ERROR))
            var pixels = render(view)
            assertTrue(pixels.count { it == Color.WHITE } > 1_000)
            assertTrue(pixels.count { it == 0xff2b2b2b.toInt() } > 20)
            assertTrue(view.textLineCount() in 1..PetSpeechBubbleView.MAX_TEXT_LINES)

            val dark = activity.resources.configuration
            dark.uiMode = (dark.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
            activity.resources.updateConfiguration(dark, activity.resources.displayMetrics)
            view.bind(bubble(name = "Build", serial = 2).copy(important = true, kind = PetSpeechKind.ERROR))
            pixels = render(view)
            assertTrue(pixels.count { it == Color.WHITE } > 1_000)
            assertTrue(pixels.count { it == 0xff2b2b2b.toInt() } > 20)
            assertTrue(view.textLineCount() in 1..PetSpeechBubbleView.MAX_TEXT_LINES)
        } finally { activity.finish() }
    }

    @Test
    fun `upper left ornament remains at fixed dp when the text widens`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        try {
            val view = PetSpeechBubbleView(activity)
            view.bind(bubble(name = "Short", serial = 1))
            val shortPixels = render(view)
            val shortWidth = view.measuredWidth
            val shortHeight = view.measuredHeight

            view.bind(bubble(name = "Long task ".repeat(80), serial = 2))
            val longPixels = render(view)
            val longWidth = view.measuredWidth
            val longHeight = view.measuredHeight
            assertTrue(longWidth > shortWidth)

            val density = view.resources.displayMetrics.density
            val ringX = (36 * density).toInt()
            val ringY = (18 * density).toInt()
            assertTrue(hasInkNear(shortPixels, shortWidth, ringX, ringY, density))
            assertTrue(hasInkNear(longPixels, longWidth, ringX, ringY, density))
            // The tail tip also keeps its lower-right dp anchor as the body grows.
            assertTrue(hasInkNear(shortPixels, shortWidth, (shortWidth - 9 * density).toInt(),
                (shortHeight - 5 * density).toInt(), density))
            assertTrue(hasInkNear(longPixels, longWidth, (longWidth - 9 * density).toInt(),
                (longHeight - 5 * density).toInt(), density))
        } finally { activity.finish() }
    }

    @Test
    fun `long running title leaves room for actual step percentage and stage`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        try {
            val view = PetSpeechBubbleView(activity)
            val query = bubble(name = "Long task ".repeat(80)).copy(
                kind = PetSpeechKind.QUERY,
                progress = PetSpeechProgress(3, 5),
                stage = PetSpeechStage.WRITING,
            )
            view.bind(query)
            measure(view)
            assertTrue(view.textLineCount() in 2..PetSpeechBubbleView.MAX_TEXT_LINES)
            assertTrue(view.visibleProgressText()!!.contains(activity.getString(R.string.pet_speech_progress_known, 3, 5, 60)))
            assertTrue(view.renderedText().contains(activity.getString(R.string.pet_speech_stage_writing)))
        } finally { activity.finish() }
    }

    @Test
    fun `impossibly shallow safe area does not render a clipped card`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        try {
            val view = PetSpeechBubbleView(activity)
            view.bind(bubble(name = "Build"))
            view.measure(View.MeasureSpec.makeMeasureSpec(220, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(8, View.MeasureSpec.AT_MOST))
            assertEquals(0, view.measuredHeight)
        } finally { activity.finish() }
    }

    private fun render(view: PetSpeechBubbleView): IntArray {
        measure(view)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val bitmap = Bitmap.createBitmap(view.measuredWidth, view.measuredHeight, Bitmap.Config.ARGB_8888)
        return try {
            view.draw(Canvas(bitmap))
            IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }
        } finally { bitmap.recycle() }
    }

    private fun hasInkNear(pixels: IntArray, width: Int, x: Int, y: Int, density: Float): Boolean {
        val radius = (3 * density).toInt().coerceAtLeast(2)
        for (py in (y - radius)..(y + radius)) for (px in (x - radius)..(x + radius)) {
            if (py >= 0 && px >= 0 && px < width && py * width + px < pixels.size && pixels[py * width + px] == 0xff2b2b2b.toInt()) return true
        }
        return false
    }

    private fun measure(view: PetSpeechBubbleView) {
        val maximum = (220 * view.resources.displayMetrics.density).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(maximum, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.AT_MOST))
        assertTrue(view.measuredWidth <= maximum)
        assertTrue(view.measuredHeight > 0)
    }

    private fun bubble(name: String, serial: Long = 1) = PetSpeechBubble(
        serial = serial,
        runId = "run-1",
        kind = PetSpeechKind.START,
        source = PetSpeechSource.AUTOMATIC,
        important = false,
        target = PetTarget("conversation-1"),
        taskName = name,
        stage = PetSpeechStage.THINKING,
        progress = PetSpeechProgress(),
        idlePhraseIndex = null,
        since = 0,
        until = 5_000,
    )
}
