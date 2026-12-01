package io.github.mangi.eta.pet

import io.github.mangi.eta.agent.runtime.GuiControlStatus
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PetSpeechStateTest {
    private val target = PetTarget("conversation-1")
    private val other = PetTarget("conversation-2", "archive", "key-2")

    private fun reducer() = PetSpeechReducer { 0 }

    @Test
    fun `start and progress replace one bubble and preserve real known progress`() {
        val r = reducer()
        r.start("run-1", target, "Build app", "Background task", 1_000)
        val start = r.state(1_000).bubble
        assertEquals(PetSpeechKind.START, start?.kind)
        assertEquals(6_000L, start?.until)

        val progress = r.updateProgress("run-1", 3, 5, null, PetSpeechStage.SHELL, null, "Background task", 2_000)
        assertEquals(1, progress.tasks.size)
        assertEquals(3, progress.tasks.getValue("run-1").progress.currentStep)
        assertEquals(5, progress.tasks.getValue("run-1").progress.totalSteps)
        assertEquals(60, progress.tasks.getValue("run-1").progress.displayPercent)
        assertEquals(PetSpeechKind.PROGRESS, progress.bubble?.kind)
        assertNotEquals(start?.serial, progress.bubble?.serial)
        assertEquals(7_000L, progress.bubble?.until)
    }

    @Test
    fun `unknown total remains indeterminate and never derives percent from a round`() {
        val r = reducer()
        r.start("run-1", target, null, "Background task", 0)
        val state = r.updateProgress("run-1", null, null, null, PetSpeechStage.TOOL, null, "Background task", 10)
        assertNull(state.tasks.getValue("run-1").progress.displayPercent)
        assertEquals(PetSpeechStage.TOOL, state.tasks.getValue("run-1").stage)
    }

    @Test
    fun `committed completion has debounce and eight second important lifetime`() {
        val r = reducer()
        r.start("run-1", target, "Sync", "Background task", 0)
        val done = r.finish("run-1", target, success = true, cancelled = false, taskName = null, fallbackTaskName = "Background task", now = 2_000)
        assertEquals(PetSpeechKind.COMPLETE, done.bubble?.kind)
        assertTrue(done.bubble!!.important)
        assertEquals(3_500L, done.bubble!!.since)
        assertEquals(11_500L, done.bubble!!.until)
        assertFalse(done.bubble!!.visible(3_499, false))
        assertTrue(done.bubble!!.visible(3_500, false))
        assertFalse(done.bubble!!.visible(11_500, false))
    }

    @Test
    fun `confirmation captures exact archive target and repeated event does not stack windows`() {
        val r = reducer()
        r.start("run-1", other, "Archive run", "Background task", 0)
        val first = r.confirmation("run-1", other, null, "Background task", 100)
        val serial = first.bubble!!.serial
        val refreshed = r.confirmation("run-1", other, null, "Background task", 1_000)
        assertEquals(PetSpeechKind.CONFIRMATION, refreshed.bubble?.kind)
        assertEquals(serial, refreshed.bubble?.serial)
        assertEquals(9_000L, refreshed.bubble?.until)
        assertEquals(other, refreshed.bubble?.target)
    }

    @Test
    fun `query exposes latest task and second query tap dismisses it`() {
        val r = reducer()
        r.start("run-1", target, "First", "Background task", 0)
        r.start("run-2", other, "Second", "Background task", 10)
        r.updateProgress("run-2", 2, 4, null, PetSpeechStage.WEB, null, "Background task", 20)
        val query = r.tap("Background task", 30)
        assertEquals(PetSpeechKind.QUERY, query.bubble?.kind)
        assertEquals("run-2", query.bubble?.runId)
        assertEquals(other, query.bubble?.target)
        assertEquals(2, query.bubble?.progress?.currentStep)
        assertNull(r.tap("Background task", 40).bubble)
    }

    @Test
    fun `idle query rotates phrases and cancellation tombstone prevents stale resurrection`() {
        val r = reducer()
        val idle = r.tap("Background task", 0).bubble
        assertEquals(PetSpeechKind.IDLE, idle?.kind)
        r.start("run-1", target, null, "Background task", 100)
        r.finish("run-1", target, success = false, cancelled = true, taskName = null, fallbackTaskName = "Background task", now = 200)
        r.event("run-1", target, AgentEvent.ToolStarted(1, "late", "shell", "ignored"), "Background task", 300)
        assertTrue(r.state(300).tasks.isEmpty())
        assertNull(r.state(300).tasks["run-1"])
    }

    @Test
    fun `gui pause creates important confirmation while acquire removes it`() {
        val r = reducer()
        r.start("run-1", target, "Review", "Background task", 0)
        val waiting = r.event("run-1", target, AgentEvent.GuiControlChanged(GuiControlStatus.UserPaused), "Background task", 10)
        assertEquals(PetSpeechKind.CONFIRMATION, waiting.bubble?.kind)
        assertEquals(8_010L, waiting.bubble?.until)
        val acquired = r.event("run-1", target, AgentEvent.GuiControlChanged(GuiControlStatus.Acquired), "Background task", 20)
        assertNull(acquired.bubble)
        assertFalse(acquired.tasks.getValue("run-1").waitingForConfirmation)
    }

    @Test
    fun `clear active tasks preserves terminal announcement but not active query`() {
        val r = reducer()
        r.start("done", target, "Done", "Background task", 0)
        r.finish("done", target, true, false, null, "Background task", 1)
        r.start("active", other, "Active", "Background task", 2)
        r.tap("Background task", 3)
        val cleared = r.clearActiveTasks(4)
        assertTrue(cleared.tasks.isEmpty())
        assertNull(cleared.bubble)

        // A separate terminal announcement survives teardown.
        val r2 = reducer()
        r2.start("done", target, "Done", "Background task", 0)
        r2.finish("done", target, true, false, null, "Background task", 1)
        assertEquals(PetSpeechKind.COMPLETE, r2.clearActiveTasks(2).bubble?.kind)
    }

    @Test
    fun `quiet mode suppresses automatic reminders but manual queries still work`() {
        val r = reducer()
        val start = r.start("run", target, "Sync", "Background task", 0).bubble!!
        assertFalse(start.visible(0, quiet = true))
        assertTrue(r.tap("Background task", 10).bubble!!.visible(10, quiet = true))
        val error = r.finish("run", target, false, false, null, "Background task", 20).bubble!!
        assertTrue(error.important)
        assertFalse(error.visible(20, quiet = true))
    }

    @Test
    fun `terminal success replaces its own confirmation and next unrelated start cannot steal it`() {
        val r = reducer()
        r.start("run", target, "Sync", "Background task", 0)
        r.confirmation("run", target, null, "Background task", 100)
        val done = r.finish("run", target, true, false, null, "Background task", 200)
        assertEquals(PetSpeechKind.COMPLETE, done.bubble?.kind)
        assertEquals(target, done.bubble?.target)
        assertEquals(done.bubble, r.start("run-2", other, null, "Background task", 500).bubble)
        assertNull(r.state(9_700).bubble)
    }

    @Test
    fun `silent scheduled style run is queryable but cannot emit start progress or final bubbles`() {
        val r = reducer()
        assertNull(r.start("run", target, "Silent", "Background task", 0, announceWhileRunning = false).bubble)
        assertNull(r.updateProgress("run", 3, 5, null, PetSpeechStage.WEB, null, "Background task", 10).bubble)
        val query = r.tap("Background task", 20).bubble!!
        assertEquals(PetSpeechKind.QUERY, query.kind)
        assertEquals(60, query.progress?.displayPercent)
        assertNull(r.finish("run", target, true, false, null, "Background task", 30, announce = false).bubble)
    }

    @Test
    fun `tool events update a query silently without resetting its deadline or exposing arguments`() {
        val r = reducer()
        val start = r.start("run", target, "Sync", "Background task", 0).bubble
        assertEquals(start, r.event("run", target, AgentEvent.ToolStarted(1, "tool", "terminal", "private args"),
            "Background task", 10).bubble)
        val query = r.tap("Background task", 20).bubble!!
        assertEquals(PetSpeechStage.SHELL, query.stage)
        assertNull(query.progress?.displayPercent)
        val updated = r.event("run", target, AgentEvent.ToolFinished(1, "tool", "terminal", "private result", 0, 0),
            "Background task", 30).bubble!!
        assertEquals(PetSpeechStage.THINKING, updated.stage)
        assertEquals(query.until, updated.until)
        assertEquals(query.serial, updated.serial)
    }

    @Test
    fun `provider terminal is ignored and a late title cannot recreate a completed task`() {
        val r = reducer()
        r.start("run", target, null, "Background task", 0)
        assertTrue(r.event("run", target, AgentEvent.RunFinished(1, 4), "Background task", 10).tasks.isNotEmpty())
        val done = r.finish("run", target, true, false, null, "Background task", 20).bubble!!
        val renamed = r.rename("run", "Found title", "Background task", 30)
        assertTrue(renamed.tasks.isEmpty())
        assertEquals("Found title", renamed.bubble?.taskName)
        assertEquals(done.until, renamed.bubble?.until)
    }
}
