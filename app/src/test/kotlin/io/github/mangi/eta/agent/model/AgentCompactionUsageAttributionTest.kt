package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgentCompactionUsageAttributionTest {
    @Test
    fun usageIdentityComesFromActualSummaryExecutorAndMissingUsageStaysNull() {
        val main = AgentModelClient.ModelConfig(
            providerId = "provider-a", providerName = "Provider A", model = "model-a", modelDisplayName = "Chat A",
            baseUrl = "https://example.invalid", apiKey = "fixture-main", systemPrompt = "",
        )
        val summary = main.copy(
            providerId = "provider-b", providerName = "Provider B", model = "model-b", modelDisplayName = "Summary B",
            apiKey = "fixture-summary",
        )
        for (custom in listOf(false, true)) for (reportsUsage in listOf(false, true)) {
            val expected = if (custom) summary else main
            val provider = object : AgentProviderClient {
                override val id = "fixture-protocol-not-provider-identity"
                override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS)
                override fun complete(
                    request: ProviderRequest,
                    runController: AgentRunController,
                    onEvent: (ProviderEvent) -> Unit,
                ): ProviderResponse {
                    assertEquals(expected.providerId, request.config.providerId)
                    assertEquals(expected.model, request.config.model)
                    if (reportsUsage) onEvent(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 900, outputTokens = 20)))
                    return ProviderResponse(AgentMessage.assistant("保留事实摘要"))
                }
            }
            val history = listOf(AgentMessage.system("固定约束"), AgentMessage.userText("此前请求"),
                AgentMessage.assistant("确认事实 ".repeat(500)))
            val outcome = AgentContextCompactor(
                main, provider, AgentRunController(),
                compactionExecutor = { if (custom) AgentCompactionExecutor(summary, provider) else null },
            ).compactWithOutcome(history, 1)
            if (reportsUsage) {
                val usage = checkNotNull(outcome.usage)
                assertEquals(expected.providerId, usage.compactionProviderId)
                assertEquals(expected.providerName, usage.compactionProviderName)
                assertEquals(expected.model, usage.compactionModel)
                assertEquals(expected.modelDisplayName, usage.compactionModelDisplayName)
                assertEquals(custom, usage.compactionUsesCustomModel)
                assertEquals(900, usage.inputTokens)
                assertEquals(20, usage.outputTokens)
                assertEquals(AgentTokenUsage.REQUEST_KIND_COMPACTION, usage.requestKind)
            } else {
                assertNull(outcome.usage)
            }
        }
    }
}
