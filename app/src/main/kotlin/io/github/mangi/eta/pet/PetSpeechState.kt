package io.github.mangi.eta.pet

import io.github.mangi.eta.agent.runtime.GuiControlStatus
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import kotlin.random.Random

/** Only bounded titles, real counters and semantic stages; never prompts, arguments or error bodies. */
internal enum class PetSpeechKind { START, PROGRESS, COMPLETE, ERROR, CONFIRMATION, QUERY, IDLE }
internal enum class PetSpeechSource { AUTOMATIC, QUERY }
internal enum class PetSpeechStage { THINKING, TOOL, SHELL, WEB, IMAGE, SUBAGENT, COMPACTING, WRITING, WAITING }

internal data class PetSpeechProgress(
    val currentStep: Int? = null,
    val totalSteps: Int? = null,
    val percent: Int? = null,
) {
    val hasKnownTotal: Boolean get() = totalSteps != null && totalSteps > 0
    val displayPercent: Int?
        get() = percent ?: if (hasKnownTotal && currentStep != null) {
            ((currentStep * 100L) / totalSteps!!.coerceAtLeast(1)).toInt().coerceIn(0, 100)
        } else null

    fun normalized(): PetSpeechProgress {
        val total = totalSteps?.takeIf { it > 0 }
        val current = currentStep?.let { if (total == null) it.coerceAtLeast(0) else it.coerceIn(0, total) }
        return copy(currentStep = current, totalSteps = total, percent = percent?.coerceIn(0, 100))
    }
}

internal data class PetSpeechTask(
    val runId: String,
    val target: PetTarget,
    val taskName: String,
    val stage: PetSpeechStage = PetSpeechStage.THINKING,
    val progress: PetSpeechProgress = PetSpeechProgress(),
    val waitingForConfirmation: Boolean = false,
    val updatedAt: Long = 0L,
    val tools: Map<String, PetSpeechStage> = emptyMap(),
    val compacting: Boolean = false,
    val writing: Boolean = false,
    val announceWhileRunning: Boolean = true,
)

internal data class PetSpeechBubble(
    val serial: Long,
    val runId: String?,
    val kind: PetSpeechKind,
    val source: PetSpeechSource,
    val important: Boolean,
    val target: PetTarget?,
    val taskName: String?,
    val stage: PetSpeechStage?,
    val progress: PetSpeechProgress?,
    val idlePhraseIndex: Int?,
    val since: Long,
    val until: Long,
) {
    fun visible(now: Long, quiet: Boolean): Boolean =
        now >= since && now < until && (!quiet || source == PetSpeechSource.QUERY)

    /** Temporary presentation only. The underlying PetScene is never mutated. */
    fun mood(base: PetMood): PetMood = when (kind) {
        PetSpeechKind.COMPLETE -> PetMood.ATTENTION
        PetSpeechKind.ERROR -> PetMood.ERROR
        PetSpeechKind.CONFIRMATION -> PetMood.NOTIFICATION
        PetSpeechKind.START, PetSpeechKind.PROGRESS, PetSpeechKind.QUERY -> when (stage) {
            PetSpeechStage.WAITING -> PetMood.NOTIFICATION
            PetSpeechStage.COMPACTING -> PetMood.SWEEPING
            PetSpeechStage.SUBAGENT -> PetMood.JUGGLING
            PetSpeechStage.TOOL, PetSpeechStage.SHELL, PetSpeechStage.WEB, PetSpeechStage.IMAGE,
            PetSpeechStage.WRITING -> PetMood.WORKING
            else -> PetMood.THINKING
        }
        PetSpeechKind.IDLE -> if (base == PetMood.SLEEPING) PetMood.WAKING else base
    }
}

internal data class PetSpeechState(
    val tasks: Map<String, PetSpeechTask> = emptyMap(),
    val latestRunId: String? = null,
    val bubble: PetSpeechBubble? = null,
    val nextUpdateAt: Long? = null,
)

/** Caller-supplied monotonic time and synchronized publication make replay and races deterministic. */
internal class PetSpeechReducer(
    private val idlePhrase: (Int) -> Int = { Random.nextInt(it) },
) {
    private val tasks = linkedMapOf<String, PetSpeechTask>()
    private val finished = linkedSetOf<String>()
    private var latestRunId: String? = null
    private var bubble: PetSpeechBubble? = null
    private var serial = 0L
    private var previousIdlePhrase = -1

    @Synchronized
    fun start(
        runId: String, target: PetTarget, taskName: String?, fallbackTaskName: String, now: Long,
        announceWhileRunning: Boolean = true,
    ): PetSpeechState {
        expireBubble(now)
        if (runId.isBlank() || runId in finished) return state(now)
        val old = tasks[runId]
        if (old != null) return state(now)
        // A continuation cancels even a not-yet-visible completion for this exact conversation.
        if (bubble?.kind == PetSpeechKind.COMPLETE && bubble?.target == target) bubble = null
        val task = PetSpeechTask(runId, target, safeTaskName(taskName, fallbackTaskName),
            updatedAt = now, announceWhileRunning = announceWhileRunning)
        tasks[runId] = task
        latestRunId = runId
        publishTask(task, PetSpeechKind.START, now)
        return state(now)
    }

    /** Provider terminal events are deliberately ignored: only finish() is a committed terminal result. */
    @Synchronized
    fun event(runId: String, target: PetTarget, event: AgentEvent, fallbackTaskName: String, now: Long): PetSpeechState {
        expireBubble(now)
        if (!PetRuntime.observes(event) || runId in finished) return state(now)
        if (event is AgentEvent.RunStarted) return start(runId, target, null, fallbackTaskName, now)
        if (runId !in tasks) start(runId, target, null, fallbackTaskName, now)
        val old = tasks[runId] ?: return state(now)
        var next = when (event) {
            is AgentEvent.ToolStarted -> old.copy(tools = old.tools + (event.toolCallId to stageForTool(event.name)), writing = false)
            is AgentEvent.HostedToolStarted -> old.copy(tools = old.tools + (event.toolCallId to stageForTool(event.name)), writing = false)
            is AgentEvent.ToolFinished -> old.copy(tools = old.tools - event.toolCallId)
            is AgentEvent.HostedToolFinished -> old.copy(tools = old.tools - event.toolCallId)
            is AgentEvent.ContextCompaction -> old.copy(compacting = event.phase == AgentEvent.ContextCompaction.PHASE_STARTED)
            is AgentEvent.RoundStarted -> old.copy(writing = false)
            is AgentEvent.AssistantBlockStart -> old.copy(writing = event.kind == AgentEvent.AssistantBlockKind.TEXT)
            is AgentEvent.GuiControlChanged -> old.copy(waitingForConfirmation = when (event.status) {
                GuiControlStatus.UserPaused -> true
                GuiControlStatus.Acquired -> false
                else -> old.waitingForConfirmation
            })
            else -> old
        }
        next = next.copy(stage = stageOf(next), updatedAt = now)
        tasks[runId] = next
        latestRunId = runId
        if (next.waitingForConfirmation && !old.waitingForConfirmation) {
            publishTask(next, PetSpeechKind.CONFIRMATION, now)
        } else if (old.waitingForConfirmation && !next.waitingForConfirmation) {
            if (bubble?.runId == runId && bubble?.kind == PetSpeechKind.CONFIRMATION) bubble = null
        }
        // Tool churn updates the query snapshot silently. Only a real milestone
        // may open a progress bubble on its own.
        if (next.stage != old.stage) {
            val query = bubble?.takeIf { it.source == PetSpeechSource.QUERY && it.runId == runId }
            if (query != null) bubble = query.copy(stage = next.stage, progress = next.progress)
            else if (event is AgentEvent.ContextCompaction && next.stage == PetSpeechStage.COMPACTING) {
                publishTask(next, PetSpeechKind.PROGRESS, now)
            }
        }
        return state(now)
    }

    @Synchronized
    fun updateProgress(
        runId: String,
        currentStep: Int?,
        totalSteps: Int?,
        progressPercent: Int?,
        stage: PetSpeechStage?,
        taskName: String?,
        fallbackTaskName: String,
        now: Long,
    ): PetSpeechState {
        expireBubble(now)
        // Explicit progress cannot create a task with a guessed conversation target.
        val old = tasks[runId] ?: return state(now)
        val progress = PetSpeechProgress(
            currentStep = currentStep ?: old.progress.currentStep,
            totalSteps = totalSteps ?: old.progress.totalSteps,
            // A new step/total pair invalidates a previous explicit percent unless resupplied.
            percent = progressPercent ?: old.progress.percent.takeIf { currentStep == null && totalSteps == null },
        ).normalized()
        val next = old.copy(
            taskName = taskName?.let { safeTaskName(it, fallbackTaskName) } ?: old.taskName,
            stage = stage ?: old.stage,
            progress = progress,
            updatedAt = now,
        )
        tasks[runId] = next
        latestRunId = runId
        if (next.stage != old.stage || next.progress != old.progress || next.taskName != old.taskName) {
            publishTask(next, PetSpeechKind.PROGRESS, now)
        }
        return state(now)
    }

    @Synchronized
    fun confirmation(runId: String, target: PetTarget, taskName: String?, fallbackTaskName: String, now: Long): PetSpeechState {
        if (runId in finished) return state(now)
        if (runId !in tasks) start(runId, target, taskName, fallbackTaskName, now)
        val old = tasks[runId] ?: return state(now)
        val next = old.copy(
            taskName = taskName?.let { safeTaskName(it, fallbackTaskName) } ?: old.taskName,
            waitingForConfirmation = true,
            stage = PetSpeechStage.WAITING,
            updatedAt = now,
        )
        tasks[runId] = next
        latestRunId = runId
        if (!old.waitingForConfirmation) publishTask(next, PetSpeechKind.CONFIRMATION, now)
        else if (bubble?.runId == runId && bubble?.kind == PetSpeechKind.CONFIRMATION) {
            bubble = bubble?.copy(taskName = next.taskName, since = now, until = now + IMPORTANT_DURATION_MS)
        }
        return state(now)
    }

    @Synchronized
    fun finish(
        runId: String, target: PetTarget, success: Boolean, cancelled: Boolean,
        taskName: String?, fallbackTaskName: String, now: Long, announce: Boolean = true,
    ): PetSpeechState {
        if (runId.isBlank() || runId in finished) return state(now)
        val task = tasks.remove(runId)
        rememberFinished(runId)
        if (latestRunId == runId) latestRunId = tasks.values.maxByOrNull { it.updatedAt }?.runId
        if (cancelled || !announce) {
            if (bubble?.runId == runId) bubble = null
            return state(now)
        }
        val completed = task?.progress?.let { it.copy(currentStep = it.totalSteps ?: it.currentStep, percent = 100) }
        publish(
            runId = runId, kind = if (success) PetSpeechKind.COMPLETE else PetSpeechKind.ERROR,
            target = target, taskName = safeTaskName(taskName, task?.taskName ?: fallbackTaskName),
            stage = null, progress = if (success) completed else null, now = now,
        )
        return state(now)
    }

    @Synchronized
    fun rename(runId: String, taskName: String, fallbackTaskName: String, now: Long): PetSpeechState {
        val name = safeTaskName(taskName, fallbackTaskName)
        tasks[runId]?.let { tasks[runId] = it.copy(taskName = name) }
        // Late title lookup may label a still-live terminal bubble; never recreate a task.
        if (bubble?.runId == runId) bubble = bubble?.copy(taskName = name)
        return state(now)
    }

    /** Repeated single taps dismiss the same query; the next tap takes a fresh snapshot/random idle line. */
    @Synchronized
    fun tap(fallbackTaskName: String, now: Long): PetSpeechState {
        expireBubble(now)
        val task = latestRunId?.let(tasks::get) ?: tasks.values.maxByOrNull { it.updatedAt }
        if (bubble?.source == PetSpeechSource.QUERY && bubble?.runId == task?.runId) {
            bubble = null
            return state(now)
        }
        if (task == null) {
            var phrase = idlePhrase(IDLE_PHRASE_COUNT).coerceIn(0, IDLE_PHRASE_COUNT - 1)
            if (phrase == previousIdlePhrase) phrase = (phrase + 1) % IDLE_PHRASE_COUNT
            previousIdlePhrase = phrase
            publish(null, PetSpeechKind.IDLE, null, null, null, null, now, PetSpeechSource.QUERY, phrase)
        } else {
            publish(task.runId, PetSpeechKind.QUERY, task.target, task.taskName.ifBlank { fallbackTaskName },
                task.stage, task.progress, now, PetSpeechSource.QUERY)
        }
        return state(now)
    }

    @Synchronized
    fun dismiss(serial: Long? = null, now: Long): PetSpeechState {
        if (serial == null || bubble?.serial == serial) bubble = null
        return state(now)
    }

    /** Teardown cancels stale active work but preserves a just-committed final announcement. */
    @Synchronized
    fun clearActiveTasks(now: Long): PetSpeechState {
        val ids = tasks.keys.toSet()
        ids.forEach(::rememberFinished)
        tasks.clear(); latestRunId = null
        if (bubble?.runId in ids) bubble = null
        return state(now)
    }

    @Synchronized
    fun state(now: Long): PetSpeechState {
        expireBubble(now)
        val current = bubble
        return PetSpeechState(tasks.toMap(), latestRunId, current,
            listOfNotNull(current?.since?.takeIf { it > now }, current?.until?.takeIf { it > now }).minOrNull())
    }

    private fun publishTask(task: PetSpeechTask, kind: PetSpeechKind, now: Long) {
        val query = bubble?.source == PetSpeechSource.QUERY && bubble?.runId == task.runId && kind == PetSpeechKind.PROGRESS
        if (!query && !task.announceWhileRunning) return
        publish(task.runId, if (query) PetSpeechKind.QUERY else kind, task.target, task.taskName,
            task.stage, task.progress, now, if (query) PetSpeechSource.QUERY else PetSpeechSource.AUTOMATIC)
    }

    private fun publish(
        runId: String?, kind: PetSpeechKind, target: PetTarget?, taskName: String?, stage: PetSpeechStage?,
        progress: PetSpeechProgress?, now: Long, source: PetSpeechSource = PetSpeechSource.AUTOMATIC,
        idlePhraseIndex: Int? = null,
    ) {
        expireBubble(now)
        val important = kind == PetSpeechKind.COMPLETE || kind == PetSpeechKind.ERROR || kind == PetSpeechKind.CONFIRMATION
        // An ordinary automatic ping cannot cover an important card. Every new
        // important event, including this run's terminal result, can replace it.
        if (source == PetSpeechSource.AUTOMATIC && !important && bubble?.important == true) return
        val since = now + if (kind == PetSpeechKind.COMPLETE) COMPLETION_DEBOUNCE_MS else 0L
        bubble = PetSpeechBubble(++serial, runId, kind, source, important, target, taskName, stage, progress,
            idlePhraseIndex, since, since + if (important) IMPORTANT_DURATION_MS else ORDINARY_DURATION_MS)
    }

    private fun expireBubble(now: Long) { if (bubble?.until?.let { it <= now } == true) bubble = null }
    private fun rememberFinished(runId: String) {
        finished += runId
        if (finished.size > 256) finished.remove(finished.first())
    }
    private fun stageOf(task: PetSpeechTask): PetSpeechStage = when {
        task.waitingForConfirmation -> PetSpeechStage.WAITING
        task.compacting -> PetSpeechStage.COMPACTING
        task.tools.isNotEmpty() -> task.tools.values.last()
        task.writing -> PetSpeechStage.WRITING
        else -> PetSpeechStage.THINKING
    }
    companion object {
        const val ORDINARY_DURATION_MS = 5_000L
        const val IMPORTANT_DURATION_MS = 8_000L
        const val COMPLETION_DEBOUNCE_MS = 1_500L
        const val IDLE_PHRASE_COUNT = 4
        private const val MAX_TASK_NAME_CHARS = 80

        fun safeTaskName(value: String?, fallback: String): String {
            fun clean(text: String): String = text.take(512).filterNot {
                it.isISOControl() && !it.isWhitespace() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
            }.trim().replace(Regex("\\s+"), " ").take(MAX_TASK_NAME_CHARS)
            return value?.let(::clean)?.takeIf(String::isNotBlank) ?: clean(fallback).ifBlank { "后台任务" }
        }

        fun stageForTool(name: String): PetSpeechStage = when (name.trim().lowercase()) {
            "shell", "terminal", "exec", "run_command", "command" -> PetSpeechStage.SHELL
            "browser", "web_search", "open_url", "fetch_url", "browser_use" -> PetSpeechStage.WEB
            "image_gen", "image_generation", "screenshot", "vision" -> PetSpeechStage.IMAGE
            "subagent", "delegate", "task" -> PetSpeechStage.SUBAGENT
            else -> PetSpeechStage.TOOL
        }
    }
}
