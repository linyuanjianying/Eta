package io.github.mangi.eta.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PetWheelHoldStateTest {
    @Test
    fun `initial state and a gesture outside icons never show hints`() {
        val state = PetWheelHoldState()
        assertIdle(state)
        assertFalse(state.poll(10_000L, TIMEOUT))
        assertFalse(state.end(10_000L, TIMEOUT))

        state.begin()
        assertTrue(state.active)
        assertNull(state.target)
        assertNull(state.hint)
        state.move(null, 100L)
        assertFalse(state.poll(10_000L, TIMEOUT))
        assertNull(state.hint)
        assertFalse(state.end(10_000L, TIMEOUT))
        assertIdle(state)
    }

    @Test
    fun `short release is not consumed and a late timer cannot resurrect a hint`() {
        val state = PetWheelHoldState()
        state.begin()
        state.move(3, 100L)

        assertFalse(state.poll(599L, TIMEOUT))
        assertNull(state.hint)
        assertFalse(state.end(599L, TIMEOUT))
        assertIdle(state)
        assertFalse(state.poll(600L, TIMEOUT))
        assertFalse(state.poll(5_000L, TIMEOUT))
        assertIdle(state)
    }

    @Test
    fun `long hold shows only the current icon exactly at the time threshold`() {
        val state = PetWheelHoldState()
        state.begin()
        state.move(2, 1_000L)

        assertEquals(2, state.target)
        assertNull(state.hint)
        assertFalse(state.poll(1_499L, TIMEOUT))
        assertNull(state.hint)
        assertTrue(state.poll(1_500L, TIMEOUT))
        assertEquals(2, state.target)
        assertEquals(2, state.hint)
        assertTrue(state.active)
        assertFalse(state.poll(1_500L, TIMEOUT))
        assertFalse(state.poll(5_000L, TIMEOUT))
        assertEquals(2, state.hint)
        assertTrue(state.end(5_000L, TIMEOUT))
        assertIdle(state)
    }

    @Test
    fun `countdown starts when an icon is entered not while the gesture is outside`() {
        val state = PetWheelHoldState()
        state.begin()
        assertFalse(state.poll(10_000L, TIMEOUT))
        state.move(4, 10_000L)

        assertFalse(state.poll(10_499L, TIMEOUT))
        assertNull(state.hint)
        assertTrue(state.poll(10_500L, TIMEOUT))
        assertEquals(4, state.hint)
    }

    @Test
    fun `moving within the same icon neither restarts its timer nor clears its hint`() {
        val state = PetWheelHoldState()
        state.begin()
        state.move(1, 100L)
        state.move(1, 450L)

        assertFalse(state.poll(599L, TIMEOUT))
        assertTrue(state.poll(600L, TIMEOUT))
        state.move(1, 650L)
        assertEquals(1, state.target)
        assertEquals(1, state.hint)
        assertFalse(state.poll(700L, TIMEOUT))
        assertTrue(state.end(700L, TIMEOUT))
        assertIdle(state)
    }

    @Test
    fun `switch before the threshold restarts timing and the old deadline cannot explain the new icon`() {
        val state = PetWheelHoldState()
        state.begin()
        state.move(0, 100L)
        state.move(4, 550L)

        assertEquals(4, state.target)
        assertNull(state.hint)
        assertFalse(state.poll(600L, TIMEOUT))
        assertFalse(state.poll(1_049L, TIMEOUT))
        assertNull(state.hint)
        assertTrue(state.poll(1_050L, TIMEOUT))
        assertEquals(4, state.hint)
    }

    @Test
    fun `switch after explaining immediately shows the next target without another countdown`() {
        val state = PetWheelHoldState()
        state.begin()
        state.move(1, 100L)
        assertTrue(state.poll(600L, TIMEOUT))
        assertEquals(1, state.hint)

        state.move(5, 650L)
        assertEquals(5, state.target)
        assertEquals(5, state.hint)
        assertFalse(state.poll(650L, TIMEOUT))
        assertFalse(state.poll(1_149L, TIMEOUT))
        assertFalse(state.poll(1_150L, TIMEOUT))
        assertEquals(5, state.hint)
        assertTrue(state.end(1_150L, TIMEOUT))
        assertIdle(state)
    }

    @Test
    fun `releasing quickly on a different icon after a hint remains consumed`() {
        val state = PetWheelHoldState()
        state.begin()
        state.move(1, 100L)
        assertTrue(state.poll(600L, TIMEOUT))
        state.move(5, 650L)

        assertEquals(5, state.hint)
        assertTrue(state.end(651L, TIMEOUT))
        assertIdle(state)
        assertFalse(state.end(652L, TIMEOUT))
    }

    @Test
    fun `leaving an explained icon clears its hint but release is still consumed`() {
        val state = PetWheelHoldState()
        state.begin()
        state.move(2, 100L)
        assertTrue(state.poll(600L, TIMEOUT))

        state.move(null, 650L)
        assertNull(state.target)
        assertNull(state.hint)
        assertFalse(state.poll(10_000L, TIMEOUT))
        assertTrue(state.end(10_000L, TIMEOUT))
        assertIdle(state)
    }

    @Test
    fun `leaving before the threshold cancels pending explanation without consuming release`() {
        val state = PetWheelHoldState()
        state.begin()
        state.move(2, 100L)
        state.move(null, 599L)

        assertFalse(state.poll(600L, TIMEOUT))
        assertNull(state.hint)
        assertFalse(state.end(10_000L, TIMEOUT))
        assertIdle(state)
    }

    @Test
    fun `reentering the same icon after leaving starts a fresh countdown`() {
        val state = PetWheelHoldState()
        state.begin()
        state.move(2, 100L)
        state.move(null, 400L)
        state.move(2, 650L)

        assertFalse(state.poll(600L + TIMEOUT, TIMEOUT))
        assertNull(state.hint)
        assertFalse(state.poll(1_149L, TIMEOUT))
        assertTrue(state.poll(1_150L, TIMEOUT))
        assertEquals(2, state.hint)
        assertTrue(state.end(1_150L, TIMEOUT))
    }

    @Test
    fun `release synchronously polls the threshold regardless of timer callback order`() {
        listOf(false, true).forEach { timerRanFirst ->
            val state = PetWheelHoldState()
            state.begin()
            state.move(3, 100L)
            if (timerRanFirst) assertTrue(state.poll(600L, TIMEOUT))

            // true tells the caller not to execute the selected action on ACTION_UP.
            assertTrue("timerRanFirst=$timerRanFirst", state.end(600L, TIMEOUT))
            assertIdle(state)
            assertFalse(state.poll(600L, TIMEOUT))
            assertFalse(state.poll(601L, TIMEOUT))
            assertFalse(state.end(601L, TIMEOUT))
            assertIdle(state)
        }
    }

    @Test
    fun `release after the deadline is consumed even when no timer poll ever ran`() {
        val state = PetWheelHoldState()
        state.begin()
        state.move(6, 100L)

        assertNull(state.hint)
        assertTrue(state.end(5_000L, TIMEOUT))
        assertIdle(state)
    }

    @Test
    fun `cancel before or after explanation clears all state and invalidates delayed polls`() {
        listOf(false, true).forEach { explained ->
            val state = PetWheelHoldState()
            state.begin()
            state.move(2, 100L)
            if (explained) assertTrue(state.poll(600L, TIMEOUT))

            state.cancel()
            assertIdle(state)
            assertFalse(state.poll(10_000L, TIMEOUT))
            assertFalse(state.end(10_000L, TIMEOUT))
            state.cancel()
            assertIdle(state)
        }
    }

    @Test
    fun `a new begin resets target hint timing and consumption even during an active hold`() {
        val state = PetWheelHoldState()
        state.begin()
        state.move(1, 100L)
        assertTrue(state.poll(600L, TIMEOUT))

        state.begin()
        assertTrue(state.active)
        assertNull(state.target)
        assertNull(state.hint)
        assertFalse(state.poll(10_000L, TIMEOUT))
        state.move(5, 10_000L)
        assertFalse(state.end(10_001L, TIMEOUT))
        assertIdle(state)
    }

    @Test
    fun `a gesture after cancel or consumed release does not inherit consumption`() {
        listOf(false, true).forEach { cancel ->
            val state = PetWheelHoldState()
            state.begin()
            state.move(1, 100L)
            assertTrue(state.poll(600L, TIMEOUT))
            if (cancel) state.cancel() else assertTrue(state.end(600L, TIMEOUT))

            state.begin()
            state.move(4, 1_000L)
            assertNull(state.hint)
            assertFalse(state.poll(1_499L, TIMEOUT))
            assertFalse(state.end(1_499L, TIMEOUT))
            assertIdle(state)
        }
    }

    @Test
    fun `zero and negative timeout explain immediately only when a target is active`() {
        listOf(0L, -1L).forEach { timeout ->
            val state = PetWheelHoldState()
            assertFalse(state.poll(100L, timeout))
            state.begin()
            assertFalse(state.poll(100L, timeout))
            state.move(2, 100L)

            assertTrue(state.poll(100L, timeout))
            assertEquals(2, state.hint)
            assertFalse(state.poll(100L, timeout))
            assertTrue(state.end(100L, timeout))
            assertIdle(state)
        }
    }

    @Test
    fun `explaining survives a gap and reentry reveals immediately without polling again`() {
        val state = PetWheelHoldState()
        state.begin()
        state.move(0, 100L)
        assertTrue(state.poll(600L, TIMEOUT))
        state.move(null, 601L)
        assertNull(state.hint)
        state.move(6, 602L)
        assertEquals(6, state.hint)
        assertFalse(state.poll(602L, TIMEOUT))
        assertTrue(state.end(602L, TIMEOUT))
        assertIdle(state)
    }

    @Test
    fun `stale moves after finish or cancel cannot restore inactive target or hint`() {
        val state = PetWheelHoldState()
        state.move(0, 0L)
        assertIdle(state)
        state.begin()
        state.move(1, 100L)
        assertTrue(state.end(600L, TIMEOUT))
        state.move(6, 601L)
        assertFalse(state.poll(10_000L, TIMEOUT))
        assertIdle(state)
        state.begin()
        state.cancel()
        state.move(3, 20_000L)
        assertIdle(state)
    }

    private fun assertIdle(state: PetWheelHoldState) {
        assertFalse(state.active)
        assertNull(state.target)
        assertNull(state.hint)
    }

    private companion object {
        const val TIMEOUT = 500L
    }
}
