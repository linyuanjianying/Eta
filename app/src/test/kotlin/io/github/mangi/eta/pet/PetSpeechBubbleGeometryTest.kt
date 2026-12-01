package io.github.mangi.eta.pet

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PetSpeechBubbleGeometryTest {
    private val screen = Rect(32, 74, 1032, 1834)

    @Test
    fun `maximum width follows density and the available screen width`() {
        assertEquals(220, PetSpeechBubbleGeometry.maxWidthPx(1f, 1000))
        assertEquals(440, PetSpeechBubbleGeometry.maxWidthPx(2f, 1000))
        assertEquals(160, PetSpeechBubbleGeometry.maxWidthPx(2f, 160))
    }

    @Test
    fun `left edge opens inward with tail on the left and keeps the sprite input clear`() {
        val body = Rect(35, 900, 95, 940)
        val hitBox = Rect(34, 890, 110, 960)
        val place = checkNotNull(PetSpeechBubbleGeometry.place(screen, body, 220, 140, 8, hitBox))
        assertEquals(PetSpeechTailSide.LEFT, place.tailSide)
        assertEquals(hitBox.right + 8, place.left)
        assertEquals(body.exactCenterY(), place.top + place.tailY, 0f)
        assertTrue(place.top < body.top)
        assertSafe(screen, hitBox, place)
    }

    @Test
    fun `right half opens left even when a centered placement above would fit`() {
        val body = Rect(790, 900, 850, 940)
        val place = checkNotNull(PetSpeechBubbleGeometry.place(screen, body, 220, 140, 8))
        assertEquals(PetSpeechTailSide.RIGHT, place.tailSide)
        assertEquals(body.left - 8, place.right)
        assertSafe(screen, body, place)
    }

    @Test
    fun `top edge keeps the card below the status bar while still pointing inward`() {
        val body = Rect(965, 81, 1020, 121)
        val place = checkNotNull(PetSpeechBubbleGeometry.place(screen, body, 320, 168, 8))
        assertEquals(PetSpeechTailSide.RIGHT, place.tailSide)
        assertTrue(place.bottom > body.bottom)
        assertSafe(screen, body, place)
    }

    @Test
    fun `narrow landscape falls below a top sprite or above a bottom sprite`() {
        val available = Rect(24, 88, 204, 340)
        for ((body, side) in listOf(
            Rect(27, 88, 77, 108) to PetSpeechTailSide.TOP,
            Rect(154, 320, 204, 340) to PetSpeechTailSide.BOTTOM,
        )) {
            val place = checkNotNull(PetSpeechBubbleGeometry.place(available, body, 164, 90, 8))
            assertEquals(side, place.tailSide)
            assertSafe(available, body, place)
        }
    }

    @Test
    fun `no safe space never overlaps or moves the sprite`() {
        val tiny = Rect(0, 0, 25, 19)
        val body = Rect(1, 1, 22, 18)
        assertNull(PetSpeechBubbleGeometry.place(tiny, body, 25, 19, 1))
        assertNull(PetSpeechBubbleGeometry.place(Rect(), body, 1, 1, 0))
        assertNull(PetSpeechBubbleGeometry.place(tiny, Rect(), 1, 1, 0))
        assertEquals(Rect(1, 1, 22, 18), body)
    }

    private fun assertSafe(screen: Rect, pet: Rect, place: PetSpeechBubblePlacement) {
        val window = Rect(place.left, place.top, place.right, place.bottom)
        assertTrue(screen.contains(window))
        assertFalse(Rect.intersects(window, pet))
    }
}
