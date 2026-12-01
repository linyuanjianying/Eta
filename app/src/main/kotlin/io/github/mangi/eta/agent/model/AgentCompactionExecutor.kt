package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient

/** A lazily resolved, explicit summary executor; null resolution follows the actual run instead. */
internal data class AgentCompactionExecutor(
    val config: AgentModelClient.ModelConfig,
    val provider: AgentProviderClient,
)
