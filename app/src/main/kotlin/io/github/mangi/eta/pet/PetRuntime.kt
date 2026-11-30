package io.github.mangi.eta.pet

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Runs in Eta's main application process, shared by chat and the optional overlay. */
internal object PetRuntime {
    private val reducer = PetReducer()
    private val mutableScene = MutableStateFlow(PetScene())
    val scene = mutableScene.asStateFlow()
    fun initialize() = tick()
    // A provider's RunFinished can precede persistence/cancellation. Only the committed host result
    // published by AgentRuntimeSession ends a run for the pet.
    fun observes(event: AgentEvent): Boolean = when (event) {
        is AgentEvent.RunStarted, is AgentEvent.GuiControlChanged,
        is AgentEvent.ToolStarted, is AgentEvent.ToolFinished,
        is AgentEvent.HostedToolStarted, is AgentEvent.HostedToolFinished,
        is AgentEvent.ContextCompaction, is AgentEvent.AssistantBlockStart -> true
        else -> false
    }
    fun event(runId: String, target: PetTarget, event: AgentEvent) {
        mutableScene.value = reducer.event(runId, target, event, System.currentTimeMillis())
    }
    fun tick() { mutableScene.value = reducer.scene(System.currentTimeMillis()) }
    fun touch() { reducer.touch(System.currentTimeMillis()); tick() }
    fun dismissNotice() { reducer.dismissNotice(); tick() }
    fun finish(runId: String, target: PetTarget, failed: Boolean, cancelled: Boolean) {
        mutableScene.value = reducer.finish(runId, target, failed, cancelled, System.currentTimeMillis())
    }
    fun clear() { reducer.clearRuns(); tick() }
}
