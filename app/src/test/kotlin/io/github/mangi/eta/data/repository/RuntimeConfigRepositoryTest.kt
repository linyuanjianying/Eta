package io.github.mangi.eta.data.repository

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.model.ApiProtocol
import io.github.mangi.eta.data.model.AssistantOverlaySettings
import io.github.mangi.eta.data.model.ConversationTitleSettings
import io.github.mangi.eta.data.model.CustomHeader
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ModelSource
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ReasoningEffort
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RuntimeConfigRepositoryTest {
    @Test
    fun responsesTurnLimitIsAnExactPerModelOptInNotAProviderOrNameHeuristic() {
        val selected = Model(
            id = "local-xingchi", modelId = "  xingchi-standalone  ", displayName = "Magpie xingchi",
            responsesTurnLimitEnabled = true,
        )
        val untouched = Model(id = "local-default", modelId = "gpt-6.1-sol", displayName = "Default")
        val provider = OpenAiCompatibleProviderSetting(
            id = "magpie", name = "Magpie", baseUrl = "https://example.invalid/v1",
            endpointMode = OpenAiEndpointMode.RESPONSES, models = listOf(selected, untouched),
        )
        val enabled = RuntimeConfigRepository.buildRuntimeConfig(provider, selected)
        assertEquals("xingchi-standalone", enabled.model)
        assertEquals(listOf(enabled.model), enabled.responsesTurnLimitModelIds)
        assertEquals(emptyList<String>(), RuntimeConfigRepository.buildRuntimeConfig(provider, untouched).responsesTurnLimitModelIds)
        assertEquals(emptyList<String>(), RuntimeConfigRepository.buildRuntimeConfig(
            provider, selected.copy(responsesTurnLimitEnabled = false),
        ).responsesTurnLimitModelIds)
        assertEquals(emptyList<String>(), RuntimeConfigRepository.buildRuntimeConfig(
            provider.copy(id = "separate-provider", models = listOf(selected.copy(responsesTurnLimitEnabled = false))),
            selected.copy(responsesTurnLimitEnabled = false),
        ).responsesTurnLimitModelIds)
        assertEquals(enabled, Json.decodeFromString<AgentModelClient.ModelConfig>(RuntimeConfigRepository.runtimeConfigJson(enabled)))
    }

    @Test
    fun responsesTurnLimitAppliesToCustomResponsesButNotOtherProtocols() {
        val model = Model(id = "local", modelId = "xingchi-standalone", displayName = "xingchi", responsesTurnLimitEnabled = true)
        val custom = io.github.mangi.eta.data.model.CustomProviderSetting(
            id = "custom", name = "Custom", baseUrl = "https://example.invalid/v1",
            endpointMode = OpenAiEndpointMode.RESPONSES,
        )
        assertEquals(listOf(model.modelId), RuntimeConfigRepository.buildRuntimeConfig(custom, model).responsesTurnLimitModelIds)
        val otherProtocols = listOf(
            custom.copy(endpointMode = OpenAiEndpointMode.CHAT_COMPLETIONS),
            OpenAiCompatibleProviderSetting(id = "chat", name = "Magpie", baseUrl = custom.baseUrl),
            io.github.mangi.eta.data.model.AnthropicProviderSetting(id = "anthropic", name = "Anthropic", baseUrl = custom.baseUrl),
            io.github.mangi.eta.data.model.GeminiProviderSetting(id = "gemini", name = "Gemini"),
        )
        for (provider in otherProtocols) {
            assertEquals(emptyList<String>(), RuntimeConfigRepository.buildRuntimeConfig(provider, model).responsesTurnLimitModelIds)
        }
    }

    @Test
    fun oldModelAndRuntimeJsonDefaultToNoResponsesTurnLimitCompatibility() {
        val model = Json.decodeFromString<Model>("""{"id":"local","modelId":"gpt-6.1-sol","displayName":"Magpie"}""")
        assertFalse(model.responsesTurnLimitEnabled)
        val runtime = Json.decodeFromString<AgentModelClient.ModelConfig>(
            """{"baseUrl":"https://example.invalid","apiKey":"","model":"gpt-6.1-sol","systemPrompt":""}""",
        )
        assertEquals(emptyList<String>(), runtime.responsesTurnLimitModelIds)
        val optedIn = model.copy(responsesTurnLimitEnabled = true, createdAt = 1L)
        assertEquals(optedIn, Json.decodeFromString<Model>(Json.encodeToString(optedIn)))
    }

    @Test
    fun emptyProviderPromptStaysEmptyAcrossRuntimeSerialization() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "prompt-provider", name = "测试", baseUrl = "https://example.invalid/v1",
        )
        val model = Model(id = "model", modelId = "fixture", displayName = "测试")
        for (prompt in listOf(null, "", "  ", "你是小满")) {
            val config = RuntimeConfigRepository.buildRuntimeConfig(provider.copy(systemPrompt = prompt), model)
            val restored = Json.decodeFromString<AgentModelClient.ModelConfig>(
                RuntimeConfigRepository.runtimeConfigJson(config),
            )
            assertEquals(prompt.orEmpty().trim(), restored.systemPrompt)
        }
    }

    @Test
    fun oauthConfigUsesBoundEndpointAndNeverSerializesApiKey() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "oauth-provider",
            name = "订阅",
            baseUrl = "https://untrusted.invalid/v1",
            apiKey = "fixture-must-not-be-projected",
            authMode = ProviderAuthModes.XAI_GROK,
            endpointMode = OpenAiEndpointMode.CHAT_COMPLETIONS,
        )
        val config = RuntimeConfigRepository.buildRuntimeConfig(
            provider,
            Model(
                id = "local-model",
                modelId = "fixture-model",
                displayName = "测试",
                apiProtocolOverride = ApiProtocol.ANTHROPIC_MESSAGES.wireId,
                baseUrlOverride = "https://untrusted-model.invalid/anthropic/v1",
            ),
        )

        assertEquals("https://cli-chat-proxy.grok.com/v1", config.baseUrl)
        assertEquals(OpenAiEndpointMode.RESPONSES, config.openAiEndpointMode)
        assertEquals(ProviderSourceTypes.XAI, config.providerSourceType)
        assertEquals(ProviderAuthModes.XAI_GROK, config.authMode)
        assertEquals("", config.apiKey)
        val exported = RuntimeConfigRepository.runtimeConfigJson(config.copy(apiKey = "fixture-must-not-be-projected"))
        assertFalse(exported.contains("fixture-must-not-be-projected"))
        assertEquals("", Json.decodeFromString<AgentModelClient.ModelConfig>(exported).apiKey)
    }

    @Test
    fun previousRuntimeJsonDefaultsToApiKeyAuthentication() {
        val restored = Json.decodeFromString<AgentModelClient.ModelConfig>(
            """{"baseUrl":"https://example.invalid/v1","apiKey":"fixture-key","model":"fixture","systemPrompt":""}""",
        )
        assertEquals(ProviderAuthModes.API_KEY, restored.authMode)
        assertEquals("fixture-key", restored.apiKey)
        assertFalse(restored.requestCompactionEnabled)
        assertEquals(95, restored.requestCompactionInterval)
    }

    @Test
    fun modelConfigDefaultsAndRequestCompactionJsonRoundTripRemainIndependent() {
        val base = AgentModelClient.ModelConfig(
            baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture", systemPrompt = "",
        )
        assertFalse(base.requestCompactionEnabled)
        assertEquals(95, base.requestCompactionInterval)
        for (enabled in listOf(false, true)) for (automatic in listOf(false, true)) {
            for (interval in listOf(1, 95, Int.MAX_VALUE)) {
                val config = base.copy(
                    requestCompactionEnabled = enabled, requestCompactionInterval = interval,
                    autoCompactionEnabled = automatic,
                )
                val raw = RuntimeConfigRepository.runtimeConfigJson(config)
                val root = Json.parseToJsonElement(raw).jsonObject
                assertEquals(enabled.toString(), root.getValue("requestCompactionEnabled").jsonPrimitive.content)
                assertEquals(interval.toString(), root.getValue("requestCompactionInterval").jsonPrimitive.content)
                assertEquals(config, Json.decodeFromString<AgentModelClient.ModelConfig>(raw))
            }
        }
    }

    @Test
    fun buildsStructuredRuntimeConfigFromProviderAndModel() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "p1",
            name = "Provider",
            baseUrl = "https://api.example.com/v1",
            apiKey = "key",
            sourceType = ProviderSourceTypes.OPENAI,
            customHeaders = listOf(CustomHeader("x-provider", "1"))
        )
        val model = Model(
            id = "m1",
            modelId = "gpt-5.5",
            displayName = "GPT-5.5",
            contextWindow = 1_000_000,
            contextWindowOverride = 256_000,
            reasoning = true,
            reasoningOverride = true,
            reasoningCapabilitiesOverride = ModelReasoningCapabilities(
                supportedEfforts = listOf(ReasoningEffort.MINIMAL),
                canDisable = true,
            ),
            customHeaders = listOf(CustomHeader("x-model", "2"))
        )

        val config = RuntimeConfigRepository.buildRuntimeConfig(provider, model)
        val raw = RuntimeConfigRepository.runtimeConfigJson(config.copy(autoCompactionEnabled = false))
        val root = Json.parseToJsonElement(raw).jsonObject

        assertEquals(ProviderTypes.OPENAI_COMPATIBLE, root.getValue("providerType").jsonPrimitive.content)
        assertEquals("gpt-5.5", root.getValue("model").jsonPrimitive.content)
        assertEquals(256_000, config.contextWindow)
        assertEquals(listOf("x-provider", "x-model"), config.customHeaders.map { it.name })
        assertEquals(ReasoningEffort.DEFAULT, config.reasoningEffort)
        assertEquals(true, config.thinkingEnabled)
        assertEquals(
            listOf(
                ReasoningEffort.OFF,
                ReasoningEffort.DEFAULT,
                ReasoningEffort.MINIMAL,
            ),
            config.reasoningCapabilities?.selectableEfforts,
        )
        assertEquals("false", root.getValue("autoCompactionEnabled").jsonPrimitive.content)
        assertEquals(config.copy(autoCompactionEnabled = false), Json.decodeFromString<AgentModelClient.ModelConfig>(raw))
        assertEquals(config.autoCompactionEnabled,
            Json.decodeFromString<AgentModelClient.ModelConfig>(RuntimeConfigRepository.runtimeConfigJson(config)).autoCompactionEnabled)
    }

    @Test
    fun titleGenerationSettingsMinimizeOrApplyConfiguredReasoningEffort() {
        val disableableConfig = AgentModelClient.ModelConfig(
            baseUrl = "https://api.example.com/v1",
            apiKey = "key",
            model = "small-thinking",
            systemPrompt = "",
            thinkingEnabled = true,
            reasoningEffort = ReasoningEffort.HIGH,
            hostedWebSearchEnabled = true,
            autoCompactionEnabled = true,
            requestCompactionEnabled = true,
            requestCompactionInterval = 1,
            reasoningCapabilities = ModelReasoningCapabilities(
                supportedEfforts = listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
                canDisable = true,
            ),
        )
        val autoDisabled = RuntimeConfigRepository.applyTitleGenerationSettings(
            disableableConfig,
            ConversationTitleSettings(enabled = true, reasoningEffort = null),
        )
        assertEquals(ReasoningEffort.OFF, autoDisabled.reasoningEffort)
        assertFalse(autoDisabled.thinkingEnabled)
        assertFalse(autoDisabled.hostedWebSearchEnabled)
        assertFalse(autoDisabled.autoCompactionEnabled)
        assertFalse(autoDisabled.requestCompactionEnabled)

        val explicitMedium = RuntimeConfigRepository.applyTitleGenerationSettings(
            disableableConfig,
            ConversationTitleSettings(enabled = true, reasoningEffort = ReasoningEffort.MEDIUM.wireValue),
        )
        assertEquals(ReasoningEffort.MEDIUM, explicitMedium.reasoningEffort)
        assertEquals(true, explicitMedium.thinkingEnabled)
        assertFalse(explicitMedium.requestCompactionEnabled)

        val mandatoryConfig = disableableConfig.copy(
            reasoningCapabilities = ModelReasoningCapabilities(
                supportedEfforts = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH),
                mandatory = true,
            ),
        )
        val autoLowest = RuntimeConfigRepository.applyTitleGenerationSettings(
            mandatoryConfig,
            ConversationTitleSettings(enabled = true, reasoningEffort = null),
        )
        assertEquals(ReasoningEffort.LOW, autoLowest.reasoningEffort)
        assertEquals(true, autoLowest.thinkingEnabled)

        val nonReasoningConfig = disableableConfig.copy(
            thinkingEnabled = false,
            reasoningEffort = ReasoningEffort.OFF,
            reasoningCapabilities = null,
        )
        val plainAuto = RuntimeConfigRepository.applyTitleGenerationSettings(
            nonReasoningConfig,
            ConversationTitleSettings(enabled = true, reasoningEffort = null),
        )
        assertEquals(ReasoningEffort.OFF, plainAuto.reasoningEffort)
        assertFalse(plainAuto.thinkingEnabled)
    }

    @Test
    fun assistantOverlaySettingsFollowDefaultOrApplyExplicitReasoningEffort() {
        val base = AgentModelClient.ModelConfig(
            baseUrl = "https://api.example.com/v1",
            apiKey = "key",
            model = "fast-overlay-model",
            systemPrompt = "",
            thinkingEnabled = true,
            reasoningEffort = ReasoningEffort.DEFAULT,
            reasoningCapabilities = ModelReasoningCapabilities(
                supportedEfforts = listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
                canDisable = true,
            ),
        )

        val followDefaultThinkingOn = RuntimeConfigRepository.applyAssistantOverlaySettings(
            base = base,
            settings = AssistantOverlaySettings(modelId = null, reasoningEffort = null),
            defaultReasoningEffort = ReasoningEffort.HIGH,
        )
        assertEquals(ReasoningEffort.HIGH, followDefaultThinkingOn.reasoningEffort)
        assertEquals(true, followDefaultThinkingOn.thinkingEnabled)

        val followDefaultThinkingOff = RuntimeConfigRepository.applyAssistantOverlaySettings(
            base = base,
            settings = AssistantOverlaySettings(modelId = null, reasoningEffort = null),
            defaultReasoningEffort = ReasoningEffort.OFF,
        )
        assertEquals(ReasoningEffort.OFF, followDefaultThinkingOff.reasoningEffort)
        assertFalse(followDefaultThinkingOff.thinkingEnabled)

        val explicitOff = RuntimeConfigRepository.applyAssistantOverlaySettings(
            base = base,
            settings = AssistantOverlaySettings(modelId = "m1", reasoningEffort = ReasoningEffort.OFF.wireValue),
            defaultReasoningEffort = ReasoningEffort.HIGH,
        )
        assertEquals(ReasoningEffort.OFF, explicitOff.reasoningEffort)
        assertFalse(explicitOff.thinkingEnabled)

        val explicitLow = RuntimeConfigRepository.applyAssistantOverlaySettings(
            base = base,
            settings = AssistantOverlaySettings(modelId = "m1", reasoningEffort = ReasoningEffort.LOW.wireValue),
            defaultReasoningEffort = ReasoningEffort.OFF,
        )
        assertEquals(ReasoningEffort.LOW, explicitLow.reasoningEffort)
        assertEquals(true, explicitLow.thinkingEnabled)
    }

    @Test
    fun modelProtocolAndBaseUrlOverrideTakesEffectForApiKeyProvider() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "gateway",
            name = "Gateway",
            baseUrl = "https://gateway.example/v1",
            apiKey = "key",
            endpointMode = OpenAiEndpointMode.RESPONSES,
            hostedWebSearchEnabled = true,
        )
        val anthropicModel = Model(
            id = "m-claude",
            modelId = "anthropic/claude",
            displayName = "Claude",
            apiProtocolOverride = ApiProtocol.ANTHROPIC_MESSAGES.wireId,
            baseUrlOverride = "https://gateway.example/anthropic/v1",
        )
        val config = RuntimeConfigRepository.buildRuntimeConfig(provider, anthropicModel)

        assertEquals(ProviderTypes.ANTHROPIC, config.providerType)
        assertEquals("https://gateway.example/anthropic/v1", config.baseUrl)
        assertEquals("", config.openAiEndpointMode)
        assertFalse(config.hostedWebSearchEnabled)
    }

    @Test
    fun visionSupportReflectsAuthoritativeCatalogAndRemoteMetadataWithoutBlockingManualModels() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "gateway",
            name = "Gateway",
            baseUrl = "https://gateway.example/v1",
            apiKey = "key",
        )
        val catalogTextOnly = Model(
            id = "cat-text",
            modelId = "glm-5.3",
            displayName = "GLM-5.3",
            inputModalities = listOf(Model.TEXT_MODALITY),
            source = ModelSource.CATALOG,
        )
        val catalogVision = Model(
            id = "cat-vision",
            modelId = "glm-5v-turbo",
            displayName = "GLM-5V-Turbo",
            inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
            source = ModelSource.CATALOG,
        )
        val remoteExplicitNoVision = Model(
            id = "remote-no-vision",
            modelId = "deepseek-v4-pro",
            displayName = "DeepSeek V4 Pro",
            attachment = false,
            source = ModelSource.REMOTE,
        )
        val remoteUnknownModalities = Model(
            id = "remote-unknown",
            modelId = "custom-vlm",
            displayName = "Custom VLM",
            inputModalities = listOf(Model.TEXT_MODALITY),
            attachment = null,
            source = ModelSource.REMOTE,
        )
        val manualModel = Model(
            id = "manual",
            modelId = "my-vlm",
            displayName = "My VLM",
            source = ModelSource.MANUAL,
        )

        assertFalse(RuntimeConfigRepository.buildRuntimeConfig(provider, catalogTextOnly).supportsImageInput)
        assertEquals(true, RuntimeConfigRepository.buildRuntimeConfig(provider, catalogVision).supportsImageInput)
        assertFalse(RuntimeConfigRepository.buildRuntimeConfig(provider, remoteExplicitNoVision).supportsImageInput)
        assertEquals(true, RuntimeConfigRepository.buildRuntimeConfig(provider, remoteUnknownModalities).supportsImageInput)
        assertEquals(true, RuntimeConfigRepository.buildRuntimeConfig(provider, manualModel).supportsImageInput)
    }
}
