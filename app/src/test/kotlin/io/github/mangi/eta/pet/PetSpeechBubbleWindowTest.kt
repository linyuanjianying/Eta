package io.github.mangi.eta.pet

import android.app.Activity
import android.app.Application
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PetSpeechBubbleWindowTest {
    private lateinit var controller: ActivityController<Activity>
    private lateinit var host: FrameLayout
    private lateinit var window: PetSpeechBubbleWindow
    private var adds = 0
    private var updates = 0
    private var removes = 0
    private var failAdds = false
    private val clicked = mutableListOf<PetSpeechBubble>()
    private val screen = Rect(22, 40, 692, 920)
    private val body = Rect(24, 425, 70, 461)

    @Before
    fun setUp() {
        ShadowChoreographer.setPaused(false)
        controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        host = FrameLayout(controller.get())
        controller.get().setContentView(host)
        ShadowChoreographer.setPaused(true)
        val wm = Proxy.newProxyInstance(WindowManager::class.java.classLoader, arrayOf(WindowManager::class.java)) { _, method, args ->
            val view = args?.firstOrNull() as View
            when (method.name) {
                "addView" -> {
                    val lp = args[1] as WindowManager.LayoutParams
                    assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, lp.type)
                    assertTrue(lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
                    adds++; host.addView(view, FrameLayout.LayoutParams(lp.width, lp.height))
                    if (failAdds) throw WindowManager.BadTokenException("test failed after attach")
                    view.layout(0, 0, lp.width, lp.height)
                }
                "updateViewLayout" -> {
                    val lp = args[1] as WindowManager.LayoutParams
                    updates++; assertSame(host, view.parent)
                    view.layout(0, 0, lp.width, lp.height)
                }
                "removeViewImmediate" -> { removes++; host.removeView(view) }
                else -> error("Unexpected WindowManager call: ${method.name}")
            }
            null
        } as WindowManager
        window = PetSpeechBubbleWindow(controller.get(), wm) { clicked += it }
    }

    @After
    fun tearDown() {
        if (::window.isInitialized) window.hide(immediate = true)
        if (::controller.isInitialized) controller.pause().stop().destroy()
    }

    @Test
    fun `consecutive messages update one root and unchanged renders do not touch layout`() {
        val one = bubble(1, "A")
        val two = bubble(2, "A much longer task title that changes the window's dimensions")
        assertTrue(window.render(one, screen, body))
        val root = host.getChildAt(0)
        assertNotNull(root)
        assertTrue(window.render(one, screen, body))
        assertEquals(0, updates)
        assertTrue(window.render(two, screen, body))
        assertEquals(1, adds)
        assertEquals(1, host.childCount)
        assertSame(root, host.getChildAt(0))
        assertEquals(1, updates)
        assertEquals(Rect(24, 425, 70, 461), body)
        window.hide(immediate = true)
        assertEquals(1, removes)
        assertEquals(0, host.childCount)
    }

    @Test
    fun `replacement between down and up cannot navigate to a different run`() {
        val first = bubble(1, "First")
        val second = bubble(2, "Second")
        assertTrue(window.render(first, screen, body))
        val root = host.getChildAt(0)
        val now = SystemClock.uptimeMillis()
        touch(root, MotionEvent.ACTION_DOWN, now)
        assertTrue(window.render(second, screen, body))
        touch(root, MotionEvent.ACTION_UP, now)
        assertTrue(clicked.isEmpty())
        touch(root, MotionEvent.ACTION_DOWN, now)
        touch(root, MotionEvent.ACTION_UP, now)
        assertEquals(listOf(second), clicked)
        assertEquals(PetTarget("archive:2", "test-source", "archive-key-2"), clicked.single().target)
    }

    @Test
    fun `failed add removes its partial root and later alerts can recover`() {
        failAdds = true
        assertFalse(window.render(bubble(1, "First"), screen, body))
        assertEquals(0, host.childCount)
        assertEquals(1, removes)
        failAdds = false
        assertTrue(window.render(bubble(2, "Second"), screen, body))
        assertEquals(1, host.childCount)
    }

    @Test
    fun `a message arriving during fade reuses the root and teardown removes it immediately`() {
        assertTrue(window.render(bubble(1, "First"), screen, body))
        val old = host.getChildAt(0)
        window.hide(immediate = false)
        old.performClick()
        assertTrue(clicked.isEmpty())
        assertTrue(window.render(bubble(2, "Second"), screen, body))
        assertSame(old, host.getChildAt(0))
        window.hide(immediate = true)
        assertEquals(0, host.childCount)
        assertTrue(clicked.isEmpty())
    }

    private fun touch(view: View, action: Int, time: Long) {
        val event = MotionEvent.obtain(time, time, action, 30f, 20f, 0)
        try { view.onTouchEvent(event) } finally { event.recycle() }
    }

    private fun bubble(serial: Long, name: String): PetSpeechBubble {
        val now = SystemClock.elapsedRealtime()
        return PetSpeechBubble(serial, "run-$serial", PetSpeechKind.ERROR, PetSpeechSource.AUTOMATIC,
            true, PetTarget("archive:$serial", "test-source", "archive-key-$serial"), name, null, null, null, now, now + 8000)
    }
}
