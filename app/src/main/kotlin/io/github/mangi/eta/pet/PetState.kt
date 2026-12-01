package io.github.mangi.eta.pet

import io.github.mangi.eta.agent.runtime.GuiControlStatus
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent

/** Native state indicator: never calls a model and never retains chat/tool parameter text. */
internal enum class PetMood(val wire: String, val label: String, val rank: Int) {
    SLEEPING("sleeping", "睡觉", 0), IDLE("idle", "待机", 1),
    WAKING("waking", "醒来", 2), THINKING("thinking", "思考", 2),
    WORKING("working", "敲代码", 3), JUGGLING("juggling", "多任务", 4),
    CARRYING("carrying", "搬运文件", 4), ATTENTION("attention", "完成", 5),
    SWEEPING("sweeping", "整理上下文", 6), NOTIFICATION("notification", "等你确认", 7),
    ERROR("error", "出错", 8),
}

internal data class PetTarget(val conversationId: String, val archiveSource: String? = null, val archiveKey: String? = null)
internal data class PetNotice(val serial: Long, val mood: PetMood, val target: PetTarget, val until: Long, val since: Long)
internal data class PetRun(
    val target: PetTarget,
    val tools: Map<String, String> = emptyMap(),
    val waiting: Boolean = false,
    val gui: Boolean = false,
    val compacting: Boolean = false,
    val writing: Boolean = false,
)
internal data class PetScene(
    val mood: PetMood = PetMood.IDLE,
    val count: Int = 0,
    val target: PetTarget? = null,
    val notice: PetNotice? = null,
    val guiBusy: Boolean = false,
    val lastActivity: Long = 0,
    val nextUpdateAt: Long? = null,
)

/** Caller supplies time; terminal tombstones reject late GUI/tool events and duplicate finishes. */
internal class PetReducer {
    private val runs = linkedMapOf<String, PetRun>()
    private val finished = linkedSetOf<String>()
    private var notice: PetNotice? = null
    private var lastActivity = 0L
    private var serial = 0L
    private var initialized = false
    private var dismissedSerial = -1L
    private var pendingSerial = -1L

    @Synchronized
    fun start(runId: String, target: PetTarget, now: Long): PetScene {
        if (runId !in finished && runId !in runs) {
            initialized = true
            lastActivity = now
            runs[runId] = PetRun(target)
            if (notice?.target == target && notice?.mood == PetMood.ATTENTION) notice = null
        }
        return scene(now)
    }

    @Synchronized
    fun event(runId: String, target: PetTarget, event: AgentEvent, now: Long): PetScene {
        if (runId in finished) return scene(now)
        initialized = true
        lastActivity = now
        val old = runs[runId] ?: PetRun(target)
        when (event) {
            is AgentEvent.RunStarted -> return start(runId, target, now)
            is AgentEvent.RunFinished, is AgentEvent.RunFailed -> finish(runId, target, event is AgentEvent.RunFailed, false, now)
            is AgentEvent.GuiControlChanged -> {
                val waiting = when (event.status) {
                    GuiControlStatus.UserPaused -> true
                    GuiControlStatus.Acquired -> false
                    else -> old.waiting
                }
                runs[runId] = old.copy(gui = event.status == GuiControlStatus.Acquired, waiting = waiting)
                if (waiting && !old.waiting) {
                    pendingSerial = ++serial
                    notice = PetNotice(pendingSerial, PetMood.NOTIFICATION, target, now + 8_000, now)
                } else if (!waiting && old.waiting && notice?.target == target && notice?.mood == PetMood.NOTIFICATION) notice = null
            }
            is AgentEvent.ToolStarted -> runs[runId] = old.copy(tools = old.tools + (event.toolCallId to event.name), writing = false)
            is AgentEvent.HostedToolStarted -> runs[runId] = old.copy(tools = old.tools + (event.toolCallId to event.name), writing = false)
            is AgentEvent.ToolFinished -> runs[runId] = old.copy(tools = old.tools - event.toolCallId)
            is AgentEvent.HostedToolFinished -> runs[runId] = old.copy(tools = old.tools - event.toolCallId)
            is AgentEvent.ContextCompaction -> runs[runId] = old.copy(compacting = event.phase == AgentEvent.ContextCompaction.PHASE_STARTED)
            is AgentEvent.RoundStarted -> runs[runId] = old.copy(writing = false)
            is AgentEvent.AssistantBlockStart -> runs[runId] = old.copy(writing = event.kind == AgentEvent.AssistantBlockKind.TEXT)
            else -> Unit
        }
        return scene(now)
    }

    @Synchronized
    fun finish(runId: String, target: PetTarget, failed: Boolean, cancelled: Boolean, now: Long): PetScene {
        if (runId in finished) return scene(now)
        runs.remove(runId)
        finished.add(runId)
        if (finished.size > 256) finished.remove(finished.first())
        lastActivity = now
        initialized = true
        if (!cancelled) {
            val mood = if (failed) PetMood.ERROR else PetMood.ATTENTION
            // A finish is not celebrated until a 1.5-second continuation debounce has elapsed.
            val since = now + if (failed) 0 else 1500
            val next = PetNotice(++serial, mood, target, since + if (failed) 6_000 else 5_200, since)
            if (notice == null || notice!!.until <= now || mood.rank >= notice!!.mood.rank) notice = next
        } else if (notice?.target == target) notice = null
        return scene(now)
    }

    @Synchronized fun touch(now: Long) { initialized = true; lastActivity = now }
    @Synchronized fun dismissNotice() { dismissedSerial = notice?.serial ?: -1 }
    /** Normal runtime service teardown must not erase the just-finished bubble. */
    @Synchronized fun clearRuns() { runs.clear() }

    @Synchronized
    fun scene(now: Long): PetScene {
        if (!initialized) { initialized = true; lastActivity = now }
        val pending = runs.values.firstOrNull { it.waiting }
        val activeNotice = notice?.takeIf { now in it.since until it.until }
        val work = runs.values.firstOrNull { it.compacting }
        val tools = runs.values.firstOrNull { it.tools.isNotEmpty() || it.writing }
        val subagents = runs.values.sumOf { run -> run.tools.values.count { it == "subagent" } }
        val mood = when {
            activeNotice?.mood == PetMood.ERROR -> PetMood.ERROR
            pending != null -> PetMood.NOTIFICATION
            work != null -> PetMood.SWEEPING
            activeNotice != null -> activeNotice.mood
            subagents > 0 -> PetMood.JUGGLING
            tools != null -> PetMood.WORKING
            runs.isNotEmpty() -> PetMood.THINKING
            now - lastActivity >= 60_000 -> PetMood.SLEEPING
            else -> PetMood.IDLE
        }
        return PetScene(
            mood = mood, count = if (mood == PetMood.JUGGLING) subagents else runs.size,
            target = if (mood == PetMood.ERROR) activeNotice?.target else pending?.target ?: activeNotice?.target ?: work?.target ?: tools?.target ?: runs.values.firstOrNull()?.target,
            notice = activeNotice?.takeIf { it.serial != dismissedSerial },
            guiBusy = runs.values.any { it.gui }, lastActivity = lastActivity,
            nextUpdateAt = listOfNotNull(
                notice?.since?.takeIf { it > now }, notice?.until?.takeIf { it > now },
                (lastActivity + 60_000).takeIf { runs.isEmpty() && it > now },
            ).minOrNull(),
        )
    }
}

internal object PetVisibility {
    fun overlay(settings: PetSettings, scene: PetScene, foreground: Boolean, unlocked: Boolean, now: Long): Boolean =
        settings.enabled && settings.overlay && !foreground && unlocked && !scene.guiBusy &&
            now >= settings.hiddenUntil && now >= settings.dismissedUntil &&
            (settings.always || scene.count > 0 || scene.notice != null || now - scene.lastActivity < 300_000)
}

internal data class PetSettings(
    val packId: String = "deepy-whale",
    val enabled: Boolean = true,
    val overlay: Boolean = false,
    val always: Boolean = false,
    val quiet: Boolean = false,
    val bodyDp: Float = 30f,
    val perch: Float = .25f,
    val rightEdge: Boolean = false,
    val vertical: Float = .65f,
    val hiddenUntil: Long = 0,
    val dismissedUntil: Long = 0,
)
