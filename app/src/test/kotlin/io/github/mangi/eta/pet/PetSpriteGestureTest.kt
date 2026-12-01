package io.github.mangi.eta.pet

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w1080dp-h1920dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class PetSpriteGestureTest {
    private lateinit var controller: ActivityController<Activity>
    private lateinit var root: FrameLayout
    private lateinit var sprite: PetSpriteView
    private var singles = 0
    private var opens = 0
    private var menus = 0
    private var dragUpdates = 0
    private var dragEnds = 0
    private val timeout get() = ViewConfiguration.getLongPressTimeout().toLong()

    @Before
    fun setUp() {
        ShadowChoreographer.setPaused(false)
        controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        root = FrameLayout(controller.get())
        controller.get().setContentView(root)
        sprite = PetSpriteView(controller.get()).apply {
            onSingleTap = { singles++ }
            onOpen = { opens++ }
            onMenu = { _, _ -> menus++ }
            onDrag = { _, _, end, _, _ -> if (end) dragEnds++ else dragUpdates++ }
            bind(mockPack(), PetScene(), bodyDp = 40f)
        }
        root.addView(sprite, FrameLayout.LayoutParams(100, 100))
        root.measure(exact(300), exact(300)); root.layout(0, 0, 300, 300)
        sprite.measure(exact(100), exact(100)); sprite.layout(50, 50, 150, 150)
        ShadowChoreographer.setPaused(true)
        ShadowSystemClock.advanceBy(0, TimeUnit.MILLISECONDS)
    }

    @After
    fun tearDown() {
        if (::root.isInitialized) root.removeAllViews()
        if (::controller.isInitialized) controller.pause().stop().destroy()
    }

    @Test
    fun `single tap confirms once only after gesture detector confirmation`() {
        tap(80f, 80f)
        assertEquals(0, singles)
        idle(ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
        assertEquals(1, singles)
        assertEquals(0, opens)
    }

    @Test
    fun `double tap opens and suppresses the pending single callback`() {
        val now = SystemClock.uptimeMillis()
        dispatch(MotionEvent.ACTION_DOWN, 80f, 80f, now)
        dispatch(MotionEvent.ACTION_UP, 80f, 80f, now + 40)
        dispatch(MotionEvent.ACTION_DOWN, 80f, 80f, now + 100)
        dispatch(MotionEvent.ACTION_UP, 80f, 80f, now + 130)
        idle(ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
        assertEquals(1, opens)
        assertEquals(0, singles)
    }

    @Test
    fun `drag cancels pending single tap and remains on existing drag callbacks`() {
        val now = SystemClock.uptimeMillis()
        dispatch(MotionEvent.ACTION_DOWN, 80f, 80f, now)
        dispatch(MotionEvent.ACTION_MOVE, 130f, 80f, now + 50)
        dispatch(MotionEvent.ACTION_UP, 130f, 80f, now + 90)
        idle(ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
        assertTrue(dragUpdates > 0)
        assertEquals(1, dragEnds)
        assertEquals(0, singles)
    }

    @Test
    fun `long press opens existing menu without leaking a single tap`() {
        val now = SystemClock.uptimeMillis()
        dispatch(MotionEvent.ACTION_DOWN, 80f, 80f, now)
        idle(timeout + 1)
        assertEquals(1, menus)
        dispatch(MotionEvent.ACTION_UP, 80f, 80f, SystemClock.uptimeMillis() + 10)
        idle(ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
        assertEquals(0, singles)
    }

    @Test
    fun `cancel and multi pointer streams never post a phantom single`() {
        val now = SystemClock.uptimeMillis()
        dispatch(MotionEvent.ACTION_DOWN, 80f, 80f, now)
        dispatch(MotionEvent.ACTION_CANCEL, 80f, 80f, now + 20)
        idle(ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
        assertEquals(0, singles)

        val next = SystemClock.uptimeMillis()
        dispatch(MotionEvent.ACTION_DOWN, 80f, 80f, next)
        val pointerDown = MotionEvent.obtain(next, next + 20, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 80f, 80f, 0)
        try { assertTrue(sprite.onTouchEvent(pointerDown)) } finally { pointerDown.recycle() }
        dispatch(MotionEvent.ACTION_UP, 80f, 80f, next + 40)
        idle(ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
        assertEquals(0, singles)
    }

    private fun tap(x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        dispatch(MotionEvent.ACTION_DOWN, x, y, now)
        dispatch(MotionEvent.ACTION_UP, x, y, now + 30)
    }

    private fun dispatch(action: Int, x: Float, y: Float, time: Long) {
        val event = MotionEvent.obtain(time, time, action, x, y, 0)
        try { assertTrue(sprite.onTouchEvent(event)) } finally { event.recycle() }
    }

    private fun idle(ms: Long) { shadowOf(android.os.Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS) }
    private fun exact(value: Int) = android.view.View.MeasureSpec.makeMeasureSpec(value, android.view.View.MeasureSpec.EXACTLY)

    private fun mockPack(): PetPack {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val animation = PetAnimation("idle", "missing.png", 1, 1, 1, PetBox(0, 0, 1, 1), true,
            listOf(PetFrame(0, 20)))
        return PetPack("gesture-test", "Gesture", "test", "test", 100, 100,
            PetBox(10, 10, 80, 80), mapOf("idle" to animation), mapOf("idle" to listOf("idle")),
            emptyMap(), emptyMap(), emptyList(), 100, File("mock"),
            hitBoxes = PetHitBoxes(PetBox(10, 10, 80, 80), PetBox(10, 10, 80, 80), PetBox(10, 10, 80, 80), emptyMap(), emptySet(), emptySet()))
    }
}
