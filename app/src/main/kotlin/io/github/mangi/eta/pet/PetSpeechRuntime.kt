package io.github.mangi.eta.pet

import android.os.SystemClock
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.core.AppStrings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-local bridge between the committed Agent runtime and the optional
 * overlay.  The reducer is synchronized so events from the runtime thread and
 * the main/UI thread cannot overwrite another active run.
 */
internal object PetSpeechRuntime {
    private val reducer = PetSpeechReducer()
    private val mutableState = MutableStateFlow(PetSpeechState())
    val state = mutableState.asStateFlow()

    private fun now(): Long = SystemClock.elapsedRealtime()
    private fun publish(next: PetSpeechState) { mutableState.value = next }
    private fun backgroundTaskName(): String = AppStrings.get(R.string.pet_speech_background_task, "后台任务")

    fun event(runId: String, target: PetTarget, event: AgentEvent) {
        synchronized(reducer) {
            publish(reducer.event(runId, target, event, backgroundTaskName(), now()))
        }
    }

    /** Start a task. [taskName] must be a stored title or another safe label, never the prompt. */
    fun start(
        runId: String,
        target: PetTarget,
        taskName: String? = null,
        announceWhileRunning: Boolean = true,
    ) {
        synchronized(reducer) {
            publish(reducer.start(runId, target, taskName, backgroundTaskName(), now(), announceWhileRunning))
        }
    }

    /**
     * Optional real progress API. Unknown totals remain indeterminate; callers
     * must not pass a round count as a fake total.
     */
    fun updateProgress(
        runId: String,
        currentStep: Int? = null,
        totalSteps: Int? = null,
        progressPercent: Int? = null,
        stage: PetSpeechStage? = null,
        taskName: String? = null,
    ) {
        synchronized(reducer) {
            publish(
                reducer.updateProgress(
                    runId, currentStep, totalSteps, progressPercent, stage, taskName,
                    backgroundTaskName(), now(),
                ),
            )
        }
    }

    /** Called only after the host has committed the terminal result. */
    fun finish(
        runId: String,
        target: PetTarget,
        success: Boolean,
        cancelled: Boolean = false,
        taskName: String? = null,
        announce: Boolean = true,
    ) {
        synchronized(reducer) {
            publish(reducer.finish(runId, target, success, cancelled, taskName, backgroundTaskName(), now(), announce))
        }
    }

    fun confirmation(
        runId: String,
        target: PetTarget,
        taskName: String? = null,
    ) {
        synchronized(reducer) {
            publish(reducer.confirmation(runId, target, taskName, backgroundTaskName(), now()))
        }
    }

    fun rename(runId: String, taskName: String) {
        synchronized(reducer) {
            publish(reducer.rename(runId, taskName, backgroundTaskName(), now()))
        }
    }

    /** Single tap on the sprite. The same query tap toggles its own bubble off. */
    fun tap() {
        synchronized(reducer) { publish(reducer.tap(backgroundTaskName(), now())) }
    }

    fun dismiss(serial: Long? = null) {
        synchronized(reducer) { publish(reducer.dismiss(serial, now())) }
    }

    fun tick() {
        synchronized(reducer) { publish(reducer.state(now())) }
    }

    /** Runtime-service teardown clears active tasks but keeps a committed terminal announcement. */
    fun clearActiveTasks() {
        synchronized(reducer) { publish(reducer.clearActiveTasks(now())) }
    }

}
