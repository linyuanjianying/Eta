package io.github.mangi.eta.pet

import io.github.mangi.eta.agent.runtime.GuiControlStatus
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

class PetReducerTest {
    private val target = PetTarget("conversation-1")
    private val otherTarget = PetTarget("conversation-2")

    private fun start(reducer: PetReducer, runId: String, target: PetTarget = this.target, now: Long = 1_000) =
        reducer.event(runId, target, AgentEvent.RunStarted(0, 0, 0, false), now)

    @Test
    fun `successful terminal notice starts after exactly 1500ms and expires at its deadline`() {
        val reducer = PetReducer()
        start(reducer, "run-1")

        reducer.event("run-1", target, AgentEvent.RunFinished(round = 1, contentChars = 12), 2_000)

        assertEquals(PetMood.IDLE, reducer.scene(3_499).mood)
        assertNull(reducer.scene(3_499).notice)
        assertEquals(PetMood.ATTENTION, reducer.scene(3_500).mood)
        assertEquals(3_500L, reducer.scene(3_500).notice?.since)
        assertEquals(8_700L, reducer.scene(3_500).notice?.until)
        assertEquals(PetMood.IDLE, reducer.scene(8_700).mood)
    }

    @Test
    fun `a same-target continuation during debounce suppresses the previous completion`() {
        val reducer = PetReducer()
        start(reducer, "turn-1", now = 100)
        reducer.event("turn-1", target, AgentEvent.RunFinished(round = 1, contentChars = 5), 200)

        val continued = start(reducer, "turn-2", now = 1_000)

        assertEquals(PetMood.THINKING, continued.mood)
        assertNull(continued.notice)
        assertEquals(target, continued.target)
    }

    @Test
    fun `terminal tombstone rejects late run and tool events`() {
        val reducer = PetReducer()
        start(reducer, "run-1")
        reducer.event("run-1", target, AgentEvent.RunFinished(round = 1, contentChars = 0), 1_100)

        reducer.event("run-1", target, AgentEvent.ToolStarted(2, "late-tool", "shell", ""), 1_200)
        reducer.event("run-1", target, AgentEvent.RunStarted(0, 0, 0, false), 1_300)
        reducer.event("run-1", target, AgentEvent.RunFailed("late failure"), 1_400)

        val scene = reducer.scene(2_600)
        assertEquals(PetMood.ATTENTION, scene.mood)
        assertEquals(0, scene.count)
        assertFalse(scene.guiBusy)
        assertEquals(target, scene.target)
    }

    @Test
    fun `concurrent tool arrival and terminal event cannot resurrect a completed run`() {
        val reducer = PetReducer()
        start(reducer, "race")
        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val workers = listOf(
            Thread {
                ready.countDown()
                go.await()
                runCatching {
                    reducer.event("race", target, AgentEvent.ToolStarted(1, "late", "browser", ""), 1_050)
                }.onFailure(failure::set)
            },
            Thread {
                ready.countDown()
                go.await()
                runCatching {
                    reducer.event("race", target, AgentEvent.RunFinished(1, 0), 1_100)
                }.onFailure(failure::set)
            },
        )
        workers.forEach(Thread::start)
        ready.await()
        go.countDown()
        workers.forEach(Thread::join)

        failure.get()?.let { throw AssertionError("concurrent reducer event failed", it) }
        val scene = reducer.scene(2_700)
        assertEquals(PetMood.ATTENTION, scene.mood)
        assertEquals(0, scene.count)
    }

    @Test
    fun `failure outranks completion while cancellation creates no notice`() {
        val reducer = PetReducer()
        start(reducer, "success")
        reducer.event("success", target, AgentEvent.RunFinished(1, 0), 1_000)
        reducer.event("failure", target, AgentEvent.RunFailed("test failure"), 1_100)
        assertEquals(PetMood.ERROR, reducer.scene(1_100).mood)

        start(reducer, "later-success", now = 1_200)
        reducer.event("later-success", target, AgentEvent.RunFinished(1, 0), 1_300)
        assertEquals(PetMood.ERROR, reducer.scene(1_300).mood)

        reducer.finish("cancelled", target, failed = true, cancelled = true, now = 1_400)
        assertEquals(PetMood.IDLE, reducer.scene(1_400).mood)
        assertNull(reducer.scene(1_400).notice)
    }

    @Test
    fun `waiting confirmation survives GUI release until reacquisition and clears on acquire`() {
        val reducer = PetReducer()
        start(reducer, "gui")

        val waiting = reducer.event(
            "gui", target, AgentEvent.GuiControlChanged(GuiControlStatus.UserPaused), 1_100,
        )
        assertEquals(PetMood.NOTIFICATION, waiting.mood)
        assertEquals(PetMood.NOTIFICATION, waiting.notice?.mood)

        val releasedWhileWaiting = reducer.event(
            "gui", target, AgentEvent.GuiControlChanged(GuiControlStatus.Released), 1_200,
        )
        assertEquals(PetMood.NOTIFICATION, releasedWhileWaiting.mood)
        assertFalse(releasedWhileWaiting.guiBusy)

        val acquired = reducer.event(
            "gui", target, AgentEvent.GuiControlChanged(GuiControlStatus.Acquired), 1_300,
        )
        assertEquals(PetMood.THINKING, acquired.mood)
        assertTrue(acquired.guiBusy)
        assertNull(acquired.notice)

        val released = reducer.event(
            "gui", target, AgentEvent.GuiControlChanged(GuiControlStatus.Released), 1_400,
        )
        assertFalse(released.guiBusy)
        assertEquals(PetMood.THINKING, released.mood)
    }

    @Test
    fun `ordinary and hosted tools are aggregated across active runs`() {
        val reducer = PetReducer()
        start(reducer, "run-1", now = 1_000)
        start(reducer, "run-2", otherTarget, now = 1_001)
        reducer.event("run-1", target, AgentEvent.ToolStarted(1, "local", "shell", "args"), 1_100)
        reducer.event("run-1", target, AgentEvent.HostedToolStarted(1, "hosted", "web_search"), 1_101)

        val working = reducer.scene(1_101)
        assertEquals(PetMood.WORKING, working.mood)
        assertEquals(2, working.count)

        reducer.event("run-1", target, AgentEvent.ToolFinished(1, "local", "shell", "ok", 0, 0), 1_200)
        reducer.event("run-1", target, AgentEvent.HostedToolFinished(1, "hosted", "web_search", true), 1_201)
        assertEquals(PetMood.THINKING, reducer.scene(1_201).mood)
        assertEquals(2, reducer.scene(1_201).count)
    }

    @Test
    fun `parallel subagent tools use the juggling mood and count`() {
        val reducer = PetReducer()
        start(reducer, "run-1")
        start(reducer, "run-2", otherTarget, now = 1_001)
        reducer.event("run-1", target, AgentEvent.HostedToolStarted(1, "sub-1", "subagent"), 1_100)
        reducer.event("run-2", otherTarget, AgentEvent.ToolStarted(1, "sub-2", "subagent", ""), 1_101)

        val scene = reducer.scene(1_101)
        assertEquals(PetMood.JUGGLING, scene.mood)
        assertEquals(2, scene.count)
    }

    @Test
    fun `quiet preserves the body but foreground lock GUI and deadlines suppress overlay`() {
        val now = 10_000L
        val visibleScene = PetScene(lastActivity = now)
        val quiet = PetSettings(enabled = true, overlay = true, quiet = true)
        assertTrue(PetVisibility.overlay(quiet, visibleScene, foreground = false, unlocked = true, now = now))
        val quietNotice = PetScene(
            notice = PetNotice(1, PetMood.ATTENTION, target, until = now + 1_000, since = now - 1_000),
            lastActivity = 1,
        )
        assertTrue(PetVisibility.overlay(quiet, quietNotice, foreground = false, unlocked = true, now = now))

        assertFalse(PetVisibility.overlay(quiet, visibleScene, foreground = true, unlocked = true, now = now))
        assertFalse(PetVisibility.overlay(quiet, visibleScene, foreground = false, unlocked = false, now = now))
        assertFalse(PetVisibility.overlay(quiet, visibleScene.copy(guiBusy = true), false, true, now))
        assertFalse(PetVisibility.overlay(quiet.copy(hiddenUntil = now + 1), visibleScene, false, true, now))
        assertFalse(PetVisibility.overlay(quiet.copy(dismissedUntil = now + 1), visibleScene, false, true, now))
        assertFalse(PetVisibility.overlay(quiet.copy(enabled = false), visibleScene, false, true, now))
        assertFalse(PetVisibility.overlay(quiet.copy(overlay = false), visibleScene, false, true, now))
    }

    @Test
    fun `always setting permits idle overlay after the activity window`() {
        val now = 500_000L
        val settings = PetSettings(enabled = true, overlay = true, always = true)
        assertTrue(PetVisibility.overlay(settings, PetScene(lastActivity = 1), false, true, now))
        assertFalse(PetVisibility.overlay(settings, PetScene(lastActivity = 1), true, true, now))
    }
}
