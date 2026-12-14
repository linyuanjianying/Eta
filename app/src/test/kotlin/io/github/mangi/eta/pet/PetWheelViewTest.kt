package io.github.mangi.eta.pet

import android.app.Activity
import android.app.Application
import android.graphics.Color
import android.graphics.Path
import android.graphics.drawable.VectorDrawable
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.asAndroidPath
import android.os.Looper
import android.os.SystemClock
import android.text.StaticLayout
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import io.github.mangi.eta.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = PetWheelViewTest.TestApplication::class,
    qualifiers = "w1080dp-h1920dp-mdpi",
)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class PetWheelViewTest {
    // Do not start Eta's Application, services, stores, network or real pet-pack loading.
    class TestApplication : Application()

    private lateinit var controller: ActivityController<Activity>
    private lateinit var root: FrameLayout
    private lateinit var view: PetWheelView
    private lateinit var placement: PetWheelPlacement
    private val actions = mutableListOf<Int>()
    private var dismissals = 0
    private var downTime = 0L
    private val labels = listOf("Chat", "Microphone", "Camera", "Pet", "Snooze", "Bedtime", "Settings")
    private val timeout get() = ViewConfiguration.getLongPressTimeout().toLong()

    @Before
    fun attachWheelToAnActivity() {
        // PAUSED Looper alone does not pause Choreographer: automatic vsync can advance
        // uptime beyond idleFor's requested deadline while selection animations run.
        org.robolectric.shadows.ShadowChoreographer.setPaused(false)
        controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity = controller.get()
        assertEquals(1f, activity.resources.displayMetrics.density, 0f)
        placement = checkNotNull(
            PetWheelGeometry.fit(
                0, 0, 1080, 1920, 1000f, 960f,
                32f, 40f, 1f, true, labels.size,
            ),
        )
        root = FrameLayout(activity)
        activity.setContentView(root)
        view = PetWheelView(activity, placement, labels) { actions += it }
        view.onDismiss = { dismissals++ }
        attachView()
        org.robolectric.shadows.ShadowChoreographer.setPaused(true)
        assertTrue("Tests must exercise a nonzero dwell deadline", timeout > 1)
    }

    @After
    fun detachAndDestroyActivity() {
        if (::root.isInitialized) root.removeAllViews()
        if (::controller.isInitialized) controller.pause().stop().destroy()
    }

    @Test
    fun `new wheel stays icon only even after an entire long press interval`() {
        assertNoHint()
        assertFalse(hasHintCallback())
        advance(timeout * 2)
        assertNoHint()
        assertTrue(actions.isEmpty())
        assertEquals(0, dismissals)
    }

    @Test
    fun `each quick tap invokes exactly its own action once and never prepares text`() {
        placement.points.forEachIndexed { index, point ->
            touch(MotionEvent.ACTION_DOWN, point)
            assertNoHint()
            assertEquals((0 until index).toList(), actions)
            advance(1)
            touch(MotionEvent.ACTION_UP, point)

            assertEquals((0..index).toList(), actions)
            assertNoHint()
            assertFalse(hasHintCallback())
            // Neither a duplicate UP nor the old delayed callback may repeat the action.
            touch(MotionEvent.ACTION_UP, point)
            advance(timeout + 1)
            assertEquals((0..index).toList(), actions)
            assertNoHint()
        }
        assertEquals(0, dismissals)
    }

    @Test
    fun `holding each icon shows only its own label exactly at timeout and release never acts`() {
        placement.points.forEachIndexed { index, point ->
            touch(MotionEvent.ACTION_DOWN, point)
            assertTrue("Attached View must actually schedule its hint", hasHintCallback())
            advance(timeout - 1)
            assertNoHint()
            assertTrue(actions.isEmpty())

            advance(1)
            assertHint(index)
            assertTrue(actions.isEmpty())
            touch(MotionEvent.ACTION_UP, point)
            assertNoHint()
            assertFalse(hasHintCallback())
            advance(timeout + 1)
            assertNoHint()
            assertTrue(actions.isEmpty())
        }
        assertEquals(0, dismissals)
    }

    @Test
    fun `movement within one icon preserves its original deadline and visible hint`() {
        val point = placement.points[3]
        val nearby = PetWheelPoint(point.x + 2f, point.y + 2f)
        touch(MotionEvent.ACTION_DOWN, point)
        advance(timeout - 1)
        touch(MotionEvent.ACTION_MOVE, nearby)
        assertNoHint()
        advance(1)
        assertHint(3)

        touch(MotionEvent.ACTION_MOVE, point)
        assertHint(3)
        touch(MotionEvent.ACTION_UP, point)
        assertNoHint()
        assertTrue(actions.isEmpty())
    }

    @Test
    fun `switch before timeout removes the old callback and gives the next icon a full interval`() {
        touch(MotionEvent.ACTION_DOWN, placement.points[0])
        advance(timeout - 1)
        touch(MotionEvent.ACTION_MOVE, placement.points[4])
        assertNoHint()

        advance(1) // The first icon's now obsolete deadline.
        assertNoHint()
        advance(timeout - 2)
        assertNoHint()
        advance(1)
        assertHint(4)
        touch(MotionEvent.ACTION_UP, placement.points[4])
        assertTrue(actions.isEmpty())
        assertNoHint()
    }

    @Test
    fun `switch after a hint immediately switches the tooltip without another timeout`() {
        touch(MotionEvent.ACTION_DOWN, placement.points[1])
        advance(timeout)
        assertHint(1)

        touch(MotionEvent.ACTION_MOVE, placement.points[5])
        assertHint(5)
        assertFalse("An explained drag must not schedule another timeout", hasHintCallback())
        touch(MotionEvent.ACTION_UP, placement.points[5])
        assertNoHint()
        assertTrue(actions.isEmpty())
        assertEquals(0, dismissals)
    }

    @Test
    fun `an explained hold stays consumed when released quickly over another icon`() {
        touch(MotionEvent.ACTION_DOWN, placement.points[1])
        advance(timeout)
        assertHint(1)
        touch(MotionEvent.ACTION_MOVE, placement.points[6])
        assertHint(6)
        touch(MotionEvent.ACTION_UP, placement.points[6])
        advance(timeout + 1)
        assertNoHint()
        assertTrue(actions.isEmpty())
        assertEquals(0, dismissals)
    }

    @Test
    fun `release at deadline is consumed even before the queued hint runnable runs`() {
        val point = placement.points[2]
        touch(MotionEvent.ACTION_DOWN, point)
        // Advance uptime without idling the PAUSED main looper: exercise the UP/timer race.
        ShadowSystemClock.advanceBy(Duration.ofMillis(timeout))
        assertNoHint()
        assertTrue(hasHintCallback())

        touch(MotionEvent.ACTION_UP, point)
        assertTrue(actions.isEmpty())
        assertNoHint()
        assertFalse(hasHintCallback())
        advance(timeout + 1)
        assertNoHint()
        assertEquals(0, dismissals)
    }

    @Test
    fun `an elapsed hold cannot execute another icon on up before the queued hint runs`() {
        touch(MotionEvent.ACTION_DOWN, placement.points[2])
        ShadowSystemClock.advanceBy(Duration.ofMillis(timeout))
        assertNoHint()
        assertTrue(hasHintCallback())

        // Regression: UP hit-testing must not discard the old icon's already elapsed dwell.
        touch(MotionEvent.ACTION_UP, placement.points[4])
        assertTrue("A completed long hold must not become an action by changing the UP target", actions.isEmpty())
        assertNoHint()
        assertFalse(hasHintCallback())
        advance(timeout + 1)
        assertNoHint()
    }

    @Test
    fun `forwarded pet gesture only starts its dwell when point enters an icon`() {
        view.beginGesture()
        assertNull(view.point(placement.hub.x, placement.hub.y))
        advance(timeout * 2)
        assertNoHint()
        assertFalse(hasHintCallback())

        val point = placement.points[3]
        assertEquals(3, view.point(point.x, point.y))
        assertTrue(hasHintCallback())
        advance(timeout - 1)
        assertNoHint()
        advance(1)
        assertHint(3)
        assertTrue("Caller must suppress the original pet drag's action", view.finishGesture())
        assertNoHint()
        assertFalse(hasHintCallback())
        assertTrue("Forwarding itself must never invoke the View's direct-touch callback", actions.isEmpty())
        advance(timeout + 1)
        assertNoHint()
        assertEquals(0, dismissals)
    }

    @Test
    fun `forwarded short gesture reports its hit and unconsumed release without executing an action`() {
        placement.points.forEachIndexed { index, point ->
            view.beginGesture()
            assertEquals(index, view.point(point.x, point.y))
            advance(1)
            assertNoHint()
            assertFalse(view.finishGesture())
            assertNoHint()
            assertFalse(hasHintCallback())
            assertTrue(actions.isEmpty())
            advance(timeout + 1)
            assertNoHint()
        }
        assertEquals(0, dismissals)
    }

    @Test
    fun `forwarded explained switch immediately shows next label and retains consumed release`() {
        view.beginGesture()
        val first = placement.points[1]
        val next = placement.points[5]
        assertEquals(1, view.point(first.x, first.y))
        advance(timeout)
        assertHint(1)

        assertEquals(5, view.point(next.x, next.y))
        assertHint(5)
        assertFalse("Explained target changes are immediate, not newly scheduled holds", hasHintCallback())
        assertTrue(view.finishGesture())
        assertNoHint()
        assertTrue(actions.isEmpty())
    }

    @Test
    fun `forwarded clearSelection cancels pending text and preserves an already consumed hold`() {
        listOf(false, true).forEach { explained ->
            view.beginGesture()
            val point = placement.points[3]
            assertEquals(3, view.point(point.x, point.y))
            advance(if (explained) timeout else timeout - 1)
            if (explained) assertHint(3) else assertNoHint()

            // PetOverlayService uses this branch when the original finger returns over the pet.
            view.clearSelection()
            assertNoHint()
            assertFalse(hasHintCallback())
            advance(timeout + 1)
            assertNoHint()
            assertEquals(explained, view.finishGesture())
            assertTrue(actions.isEmpty())
            assertEquals(0, dismissals)
        }
    }

    @Test
    fun `forwarded finish also consumes a deadline whose runnable has not run`() {
        view.beginGesture()
        val point = placement.points[4]
        assertEquals(4, view.point(point.x, point.y))
        ShadowSystemClock.advanceBy(Duration.ofMillis(timeout))
        assertNoHint()
        assertTrue(view.finishGesture())
        assertFalse(hasHintCallback())
        advance(timeout + 1)
        assertNoHint()
        assertTrue(actions.isEmpty())
    }

    @Test
    fun `forwarded target change cannot erase an elapsed hold before its runnable runs`() {
        view.beginGesture()
        val first = placement.points[2]
        val next = placement.points[4]
        assertEquals(2, view.point(first.x, first.y))
        ShadowSystemClock.advanceBy(Duration.ofMillis(timeout))
        assertNoHint()
        assertEquals(4, view.point(next.x, next.y))

        assertTrue("The original pet stream must still suppress execution after an elapsed hold", view.finishGesture())
        assertNoHint()
        assertFalse(hasHintCallback())
        assertTrue(actions.isEmpty())
    }

    @Test
    fun `a new forwarded gesture removes an earlier pending timer and resets previous consumption`() {
        val first = placement.points[0]
        val next = placement.points[6]
        view.beginGesture()
        view.point(first.x, first.y)
        advance(timeout - 1)
        view.beginGesture()
        assertNoHint()
        assertFalse(hasHintCallback())
        advance(1)
        assertNoHint()

        view.point(next.x, next.y)
        advance(timeout)
        assertHint(6)
        view.beginGesture()
        assertNoHint()
        assertFalse(hasHintCallback())
        assertEquals(0, view.point(first.x, first.y))
        assertFalse("A new gesture must not inherit an explained hold", view.finishGesture())
        assertTrue(actions.isEmpty())
    }

    @Test
    fun `releasing in the transparent pet hole or between icons never invokes an action`() {
        val gap = gapBetweenFirstTwoIcons()
        listOf(placement.hub, gap).forEach { point ->
            val previousDismissals = dismissals
            touch(MotionEvent.ACTION_DOWN, point)
            assertNoHint()
            assertFalse(hasHintCallback())
            advance(timeout + 1)
            assertNoHint()
            touch(MotionEvent.ACTION_UP, point)
            assertTrue(actions.isEmpty())
            assertEquals(previousDismissals + 1, dismissals)
        }
    }

    @Test
    fun `moving from an icon into hole gap or outside cancels its pending hint and cannot act on release`() {
        val misses = listOf(
            placement.hub,
            gapBetweenFirstTwoIcons(),
            PetWheelPoint(-1f, placement.hub.y),
            PetWheelPoint(placement.width.toFloat(), placement.hub.y),
            PetWheelPoint(placement.hub.x, -1f),
            PetWheelPoint(placement.hub.x, placement.height.toFloat()),
        )
        misses.forEach { point ->
            val previousDismissals = dismissals
            touch(MotionEvent.ACTION_DOWN, placement.points[2])
            advance(timeout - 1)
            touch(MotionEvent.ACTION_MOVE, point)
            assertNoHint()
            assertFalse(hasHintCallback())
            advance(timeout + 1)
            assertNoHint()
            touch(MotionEvent.ACTION_UP, point)
            assertTrue(actions.isEmpty())
            assertEquals(previousDismissals + 1, dismissals)
        }
    }

    @Test
    fun `leaving an explained icon clears its text but does not turn release into a dismiss or action`() {
        touch(MotionEvent.ACTION_DOWN, placement.points[2])
        advance(timeout)
        assertHint(2)
        touch(MotionEvent.ACTION_MOVE, placement.hub)
        assertNoHint()
        assertFalse(hasHintCallback())
        advance(timeout + 1)
        touch(MotionEvent.ACTION_UP, placement.hub)
        assertNoHint()
        assertTrue(actions.isEmpty())
        assertEquals(0, dismissals)
    }

    @Test
    fun `reentering an icon after a gap requires a fresh uninterrupted dwell`() {
        val point = placement.points[0]
        touch(MotionEvent.ACTION_DOWN, point)
        advance(timeout - 1)
        touch(MotionEvent.ACTION_MOVE, gapBetweenFirstTwoIcons())
        advance(timeout + 1)
        assertNoHint()
        touch(MotionEvent.ACTION_MOVE, point)
        advance(timeout - 1)
        assertNoHint()
        advance(1)
        assertHint(0)
        touch(MotionEvent.ACTION_UP, point)
        assertTrue(actions.isEmpty())
    }

    @Test
    fun `cancel before or after explanation clears the timer and ignores a later up over an icon`() {
        assertAbortedStream { touch(MotionEvent.ACTION_CANCEL, placement.points[2]) }
    }

    @Test
    fun `a real second pointer cancels before or after explanation and cannot resume with the primary up`() {
        assertAbortedStream {
            secondPointer(MotionEvent.ACTION_POINTER_DOWN)
            secondPointer(MotionEvent.ACTION_POINTER_UP)
        }
    }

    @Test
    fun `outside notification cancels before or after explanation and ignores a later icon up`() {
        assertAbortedStream { touch(MotionEvent.ACTION_OUTSIDE, placement.points[2]) }
    }

    @Test
    fun `detach removes a pending runnable and stale up cannot execute after reattachment`() {
        val point = placement.points[2]
        touch(MotionEvent.ACTION_DOWN, point)
        advance(timeout - 1)
        val handler = checkNotNull(view.handler)
        val task = hintTask()
        assertTrue(handler.hasCallbacks(task)) // Positive control for actual queue removal.

        root.removeView(view)
        assertFalse(view.isAttachedToWindow)
        assertFalse("Detach must remove the runnable, not merely hide its effect", handler.hasCallbacks(task))
        assertNoHint()
        advance(timeout * 2)
        assertNoHint()
        assertTrue(actions.isEmpty())
        assertEquals(0, dismissals)

        attachView()
        touch(MotionEvent.ACTION_UP, point)
        assertTrue(actions.isEmpty())
        touch(MotionEvent.ACTION_DOWN, point)
        touch(MotionEvent.ACTION_UP, point)
        assertEquals(listOf(2), actions)
        assertNoHint()
    }

    @Test
    fun `detach also clears already prepared tooltip text`() {
        touch(MotionEvent.ACTION_DOWN, placement.points[6])
        advance(timeout)
        assertHint(6)
        root.removeView(view)
        assertNoHint()
        advance(timeout * 2)
        assertNoHint()
        assertTrue(actions.isEmpty())
        assertEquals(0, dismissals)
    }

    @Test
    fun `seven ordered official Tabler VectorDrawables contain parseable colored paths`() {
        val expectedIds = listOf(R.drawable.ic_tabler_headphones, R.drawable.ic_tabler_waveform,
            R.drawable.ic_tabler_focus_centered, R.drawable.ic_tabler_cat, R.drawable.ic_tabler_paw_off,
            R.drawable.ic_tabler_moon_stars, R.drawable.ic_tabler_settings)
        assertEquals(expectedIds, PetWheelView.iconResources)
        assertEquals(7, expectedIds.size)
        expectedIds.forEachIndexed { index, id ->
            val drawable = view.context.getDrawable(id)
            assertTrue("Icon $index must be an Android VectorDrawable", drawable is VectorDrawable)
            assertEquals(24, checkNotNull(drawable).intrinsicWidth)
            assertEquals(24, drawable.intrinsicHeight)
            val parser = view.context.resources.getXml(id)
            try {
                val pathData = mutableListOf<String>()
                val colors = mutableListOf<String>()
                while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "path") {
                        pathData += checkNotNull(parser.getAttributeValue("http://schemas.android.com/apk/res/android", "pathData"))
                        colors += checkNotNull(parser.getAttributeValue("http://schemas.android.com/apk/res/android", "strokeColor"))
                    }
                    parser.next()
                }
                assertTrue("Official vector $index must contain a path", pathData.isNotEmpty())
                pathData.forEach { data ->
                    val path = Path(PathParser().parsePathString(data).toPath().asAndroidPath())
                    assertFalse("Vector path $index must not be empty", path.isEmpty)
                }
                val expectedColor = Color.parseColor(if (index == 3 || index == 4) "#38BDF8" else "#F1F5F9")
                val actualColors = colors.mapNotNull { runCatching { Color.parseColor(it) }.getOrNull() }
                assertTrue("Icon $index stroke colors=$colors", actualColors.any {
                    (it and 0x00FFFFFF) == (expectedColor and 0x00FFFFFF)
                })
            } finally { parser.close() }
        }
        assertNoHint()
    }

    private fun assertAbortedStream(abort: () -> Unit) {
        listOf(false, true).forEach { explained ->
            val beforeDismissals = dismissals
            val beforeActions = actions.toList()
            touch(MotionEvent.ACTION_DOWN, placement.points[2])
            advance(if (explained) timeout else timeout - 1)
            if (explained) assertHint(2) else assertNoHint()
            abort()
            assertNoHint()
            assertFalse(hasHintCallback())
            assertEquals(beforeDismissals + 1, dismissals)
            advance(timeout + 1)
            touch(MotionEvent.ACTION_MOVE, placement.points[4])
            touch(MotionEvent.ACTION_UP, placement.points[4])
            assertEquals(beforeActions, actions)
            assertNoHint()
            assertEquals(beforeDismissals + 1, dismissals)

            // Cancellation must not poison the next independent gesture.
            touch(MotionEvent.ACTION_DOWN, placement.points[0])
            touch(MotionEvent.ACTION_UP, placement.points[0])
            assertEquals(beforeActions + 0, actions)
            assertNoHint()
        }
    }

    @Test
    fun `shifted corner wheel protects the pet and can select all original actions`() {
        val petX = 308.25f
        val petY = 79.25f
        mountWheel(checkNotNull(PetWheelGeometry.fit(0, 0, 360, 708, petX, petY,
            44f, 41f, 1f, true, labels.size)))
        val pet = PetWheelPoint(petX - placement.left, petY - placement.top)
        assertTrue(placement.protects(pet.x, pet.y))
        assertTrue(pet.y in 0f..<placement.height.toFloat())
        view.beginGesture()
        assertNull(view.point(pet.x, pet.y))
        assertFalse(hasHintCallback())
        assertFalse(view.finishGesture())
        assertTrue(actions.isEmpty())
        placement.points.forEachIndexed { index, point ->
            touch(MotionEvent.ACTION_DOWN, point)
            touch(MotionEvent.ACTION_UP, point)
            assertEquals((0..index).toList(), actions)
        }
    }

    @Test
    fun `compact wheel keeps its tap targets and its dwell hint inside the view`() {
        mountWheel(checkNotNull(PetWheelGeometry.fit(0, 0, 190, 190, 169f, 95f,
            12f, 16f, 1f, true, labels.size)))
        assertTrue(placement.designDensity < 1f)
        val point = placement.points[6]
        touch(MotionEvent.ACTION_DOWN, point)
        advance(timeout)
        assertHint(6)
        val bounds = PetWheelView::class.java.getDeclaredField("hintBounds")
            .apply { isAccessible = true }.get(view) as android.graphics.RectF
        assertTrue(bounds.left >= 0 && bounds.right <= view.width)
        assertTrue(bounds.top >= 0 && bounds.bottom <= view.height)
        touch(MotionEvent.ACTION_UP, point)
        assertTrue(actions.isEmpty())
        touch(MotionEvent.ACTION_DOWN, point)
        touch(MotionEvent.ACTION_UP, point)
        assertEquals(listOf(6), actions)
    }

    private fun mountWheel(newPlacement: PetWheelPlacement) {
        root.removeAllViews()
        placement = newPlacement
        view = PetWheelView(controller.get(), placement, labels) { actions += it }
        view.onDismiss = { dismissals++ }
        attachView()
    }

    private fun attachView() {
        root.addView(view, FrameLayout.LayoutParams(placement.width, placement.height))
        shadowOf(Looper.getMainLooper()).idle()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(placement.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(placement.height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, placement.width, placement.height)
        assertTrue("postDelayed must use the attached View's main Handler", view.isAttachedToWindow)
        assertEquals(placement.width, view.width)
        assertEquals(placement.height, view.height)
    }

    private fun advance(millis: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)
    }

    private fun touch(action: Int, point: PetWheelPoint) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downTime = now
        val event = MotionEvent.obtain(downTime, now, action, point.x, point.y, 0)
        try {
            assertTrue("Wheel should consume action $action", view.dispatchTouchEvent(event))
        } finally {
            event.recycle()
        }
    }

    private fun secondPointer(action: Int) {
        val properties = Array(2) { index ->
            MotionEvent.PointerProperties().apply {
                id = index
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coordinates = arrayOf(placement.points[2], placement.points[4]).map { point ->
            MotionEvent.PointerCoords().apply {
                x = point.x
                y = point.y
                pressure = 1f
                size = 1f
            }
        }.toTypedArray()
        val encodedAction = action or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val event = MotionEvent.obtain(
            downTime, SystemClock.uptimeMillis(), encodedAction, 2, properties, coordinates,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        try {
            assertTrue(view.dispatchTouchEvent(event))
        } finally {
            event.recycle()
        }
    }

    private fun gapBetweenFirstTwoIcons(): PetWheelPoint {
        val first = placement.points[0]
        val second = placement.points[1]
        return PetWheelPoint((first.x + second.x) / 2, (first.y + second.y) / 2).also { gap ->
            assertTrue(gap.x in 0f..<view.width.toFloat() && gap.y in 0f..<view.height.toFloat())
            assertTrue(hypot(gap.x - placement.hub.x, gap.y - placement.hub.y) > placement.clearRadius)
            assertTrue(placement.points.all { hypot(gap.x - it.x, gap.y - it.y) > placement.buttonRadius })
        }
    }

    // Verify actual prepared text as well as the public index, without depending on pixel rendering.
    private fun assertNoHint() {
        assertNull(view.visibleHint)
        assertNull(hintLayout())
    }

    private fun assertHint(index: Int) {
        assertEquals(index, view.visibleHint)
        val layout = hintLayout()
        assertNotNull("A visible hint must prepare its label", layout)
        assertEquals(labels[index], checkNotNull(layout).text.toString())
    }

    private fun hintLayout(): StaticLayout? = PetWheelView::class.java.getDeclaredField("hintLayout")
        .apply { isAccessible = true }.get(view) as StaticLayout?

    private fun hintTask(): Runnable = PetWheelView::class.java.getDeclaredField("hintTask")
        .apply { isAccessible = true }.get(view) as Runnable

    private fun hasHintCallback(): Boolean = checkNotNull(view.handler).hasCallbacks(hintTask())
}
