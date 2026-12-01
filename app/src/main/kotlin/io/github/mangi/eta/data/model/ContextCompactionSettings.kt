package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

/**
 * Selects the executor for context summaries, not the models allowed to trigger compaction.
 *
 * [providerId] is ProviderSetting.id and [modelId] is the local Model.id, never its API name.
 * Both null means follow the actual model of the running session. A custom selection is valid
 * only as a complete, enabled provider/model pair; dangling references must not select a fallback.
 * Partial/invalid values are retained so readers can report them as unavailable instead of silently
 * changing an explicitly configured executor to the main model.
 */
@Serializable
internal data class ContextCompactionSettings(
    val providerId: String? = null,
    val modelId: String? = null,
) {
    val followsMainModel: Boolean
        get() = providerId == null && modelId == null

    val hasCompleteSelection: Boolean
        get() = !providerId.isNullOrBlank() && !modelId.isNullOrBlank()
}
