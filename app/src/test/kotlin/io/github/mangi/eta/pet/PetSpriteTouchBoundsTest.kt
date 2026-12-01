package io.github.mangi.eta.pet

import android.app.Application
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PetSpriteTouchBoundsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `bind and layout use animation hit boxes including sleeping at fractional scale`() {
        val pack = mockPack()
        val view = PetSpriteView(context)
        val callbackBounds = mutableListOf<Rect>()
        view.onTouchBoundsChanged = { callbackBounds += Rect(view.touchBounds()) }
        callbackBounds.clear()

        bindAndLayout(view, pack, PetMood.IDLE, scaleMultiplier = 1.25f)
        assertEquals(Rect(12, 15, 50, 40), view.touchBounds())
        assertEquals(view.touchBounds(), callbackBounds.last())

        bindAndLayout(view, pack, PetMood.WORKING, scaleMultiplier = 1.25f)
        assertEquals(Rect(2, 3, 90, 48), view.touchBounds())
        assertEquals(view.touchBounds(), callbackBounds.last())

        bindAndLayout(view, pack, PetMood.SLEEPING, scaleMultiplier = 1.25f)
        assertEquals(Rect(25, 12, 75, 50), view.touchBounds())
        assertEquals(view.touchBounds(), callbackBounds.last())
    }

    @Test
    fun `touch bounds are clipped to the actual laid out view size`() {
        val view = PetSpriteView(context)
        bindAndLayout(
            view = view,
            pack = mockPack(),
            mood = PetMood.WORKING,
            scaleMultiplier = 1.25f,
            width = 40,
            height = 30,
        )

        assertEquals(Rect(2, 3, 40, 30), view.touchBounds())
    }

    @Test
    fun `action down in transparent canvas area is rejected`() {
        val view = PetSpriteView(context)
        bindAndLayout(view, mockPack(), PetMood.IDLE, scaleMultiplier = 1.25f)
        val hit = view.touchBounds()

        assertFalse(dispatch(view, MotionEvent.ACTION_DOWN, 0f, 0f))
        assertTrue(dispatch(view, MotionEvent.ACTION_DOWN, hit.centerX().toFloat(), hit.centerY().toFloat()))
        dispatch(view, MotionEvent.ACTION_CANCEL, hit.centerX().toFloat(), hit.centerY().toFloat())
    }

    private fun bindAndLayout(
        view: PetSpriteView,
        pack: PetPack,
        mood: PetMood,
        scaleMultiplier: Float,
        width: Int = 200,
        height: Int = 200,
    ) {
        val density = view.resources.displayMetrics.density
        val bodyDp = pack.body.h.toFloat() / density
        view.bind(
            next = pack,
            scene = PetScene(mood = mood),
            bodyDp = bodyDp,
            scaleMultiplier = scaleMultiplier,
        )
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
    }

    private fun dispatch(view: PetSpriteView, action: Int, x: Float, y: Float): Boolean {
        val event = MotionEvent.obtain(0L, 1L, action, x, y, 0)
        return try {
            view.onTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun mockPack(): PetPack {
        val animations = listOf("idle", "wide", "sleep").associateWith { name ->
            PetAnimation(
                name = name,
                sheet = "mock-$name.png",
                frameW = 1,
                frameH = 1,
                cols = 1,
                box = PetBox(0, 0, 1, 1),
                loop = true,
                frames = listOf(PetFrame(index = 0, ms = 10)),
            )
        }
        return PetPack(
            id = "touch-bounds-test",
            name = "Touch bounds test",
            author = "test",
            license = "test",
            width = 100,
            height = 80,
            body = PetBox(0, 0, 100, 20),
            animations = animations,
            states = mapOf(
                "idle" to listOf("idle"),
                "working" to listOf("wide"),
                "sleeping" to listOf("sleep"),
            ),
            reactions = emptyMap(),
            tiers = emptyMap(),
            idleAnimations = emptyList(),
            wakeMs = 1_000L,
            directory = File("mock-pet-pack"),
            hitBoxes = PetHitBoxes(
                default = PetBox(10, 12, 30, 20),
                wide = PetBox(2, 3, 70, 35),
                sleeping = PetBox(20, 10, 40, 30),
                byAnimation = emptyMap(),
                wideAnimations = setOf("wide"),
                sleepingAnimations = setOf("sleep"),
            ),
        )
    }
}
