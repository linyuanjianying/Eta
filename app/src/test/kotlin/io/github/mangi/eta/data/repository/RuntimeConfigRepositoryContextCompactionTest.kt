package io.github.mangi.eta.data.repository

import android.content.Context
import android.content.SharedPreferences
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.config.RequestCompactionTarget
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.AnthropicProviderSetting
import io.github.mangi.eta.data.model.ContextCompactionSettings
import io.github.mangi.eta.data.model.CustomBody
import io.github.mangi.eta.data.model.CustomHeader
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.model.withModels
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Pure selection / config regressions: no global selection or provider repair is required. */
class RuntimeConfigRepositoryContextCompactionTest {
    private val model = Model(id = "local-model", modelId = "tenant/Model:Preview-v2", displayName = "Same name")
    private val provider = OpenAiCompatibleProviderSetting(
        id = "summary-provider", name = "Same provider name", baseUrl = "https://example.invalid/v1",
        apiKey = "fixture", models = listOf(model),
    )
    private val selection = ContextCompactionSettings(providerId = provider.id, modelId = model.id)

    @Test
    fun emptySettingsAndEmptyJsonFollowTheActualRunByReturningNull() {
        assertEquals(ContextCompactionSettings(), Json.decodeFromString<ContextCompactionSettings>("{}"))
        assertNull(resolve(ContextCompactionSettings(), emptyList()))
        assertNull(resolve(ContextCompactionSettings(), listOf(provider)))
    }

    @Test
    fun completePairResolvesTheExactProviderAndLocalModelRow() {
        val resolved = requireNotNull(resolve(selection, listOf(provider)))
        assertSame(provider, resolved.provider)
        assertSame(model, resolved.model)
        assertEquals(model.modelId, RuntimeConfigRepository.buildRuntimeConfig(resolved.provider, resolved.model).model)
    }

    @Test
    fun identicalApiAndDisplayNamesAcrossProvidersDoNotChangeSelection() {
        val otherModel = model.copy(id = "other-local-model")
        val other = provider.copy(id = "other-provider", models = listOf(otherModel))
        val resolved = requireNotNull(resolve(
            ContextCompactionSettings(providerId = other.id, modelId = otherModel.id),
            listOf(provider, other),
        ))
        assertSame(other, resolved.provider)
        assertSame(otherModel, resolved.model)
        assertUnavailable(selection.copy(providerId = other.id), listOf(provider, other))
    }

    @Test
    fun evenAnIdenticalLocalIdIsScopedToTheSelectedProvider() {
        val otherModel = model.copy(modelId = "different/API:Model")
        val other = provider.copy(id = "other-provider", models = listOf(otherModel))
        val resolved = requireNotNull(resolve(selection.copy(providerId = other.id), listOf(provider, other)))
        assertSame(other, resolved.provider)
        assertSame(otherModel, resolved.model)
    }

    @Test
    fun partialOrBlankReferencesAreFailuresRatherThanAnUnselectedDefault() {
        for (settings in listOf(
            ContextCompactionSettings(providerId = provider.id),
            ContextCompactionSettings(modelId = model.id),
            ContextCompactionSettings(providerId = "", modelId = model.id),
            ContextCompactionSettings(providerId = provider.id, modelId = " \t"),
            ContextCompactionSettings(providerId = "", modelId = ""),
            ContextCompactionSettings(providerId = " "),
            ContextCompactionSettings(modelId = ""),
        )) {
            assertUnavailable(settings, listOf(provider))
        }
    }

    @Test
    fun missingOrDisabledProviderNeverFallsBackToAnEnabledProvider() {
        assertUnavailable(selection.copy(providerId = "deleted-provider"), listOf(provider))
        assertUnavailable(selection, emptyList())
        assertUnavailable(selection, listOf(provider.copy(isEnabled = false), provider.copy(id = "fallback")))
    }

    @Test
    fun missingOrDisabledModelNeverFallsBackToAnotherEnabledModel() {
        val enabledAlternative = model.copy(id = "alternative")
        assertUnavailable(selection, listOf(provider.copy(models = listOf(enabledAlternative))))
        assertUnavailable(selection, listOf(provider.copy(models = emptyList())))
        assertUnavailable(selection, listOf(provider.copy(models = listOf(
            model.copy(isEnabled = false), enabledAlternative,
        ))))
    }

    @Test
    fun aModelInAnotherProviderCannotRepairADeletedSelectedRow() {
        val other = provider.copy(id = "other-provider")
        assertUnavailable(selection, listOf(provider.copy(models = emptyList()), other))
    }

    @Test
    fun apiModelIdsDisplayNamesAndPaddedReferencesAreNotLocalRowIds() {
        assertUnavailable(selection.copy(modelId = model.modelId), listOf(provider))
        assertUnavailable(selection.copy(modelId = model.displayName), listOf(provider))
        assertUnavailable(selection.copy(modelId = " ${model.id} "), listOf(provider))
        assertUnavailable(selection.copy(providerId = " ${provider.id} "), listOf(provider))
    }

    @Test
    fun customApiModelNamesKeepTheExistingBuildTrimContractOnly() {
        for (apiModel in listOf("tenant/Case-Sensitive:preview-v3", "vendor/model@revision+custom", "  vendor/Case:V2  ")) {
            val custom = model.copy(modelId = apiModel)
            val selectedProvider = provider.copy(models = listOf(custom))
            val resolved = requireNotNull(resolve(selection, listOf(selectedProvider)))
            val base = RuntimeConfigRepository.buildRuntimeConfig(resolved.provider, resolved.model)
            val summary = RuntimeConfigRepository.contextCompactionSummaryConfig(base)
            assertEquals(apiModel, resolved.model.modelId)
            assertEquals(apiModel.trim(), summary.model)
            assertEquals(base.model, summary.model)
        }
    }

    @Test
    fun summaryConfigDisablesToolsSearchAndRecursiveCompactionWithoutChangingReasoning() {
        val base = AgentModelClient.ModelConfig(
            providerId = "chosen-provider", providerName = "chosen", baseUrl = "https://example.invalid/v1",
            apiKey = "fixture", model = "mandatory-reasoning", systemPrompt = "stable prompt",
            terminalTools = true, browserTools = true, deviceDirectTools = true,
            deviceSensitiveReadTools = true, deviceSensitiveActionTools = true, subagentTools = true,
            hostedWebSearchEnabled = true, supportsSearchSuggestions = true,
            autoCompactionEnabled = true, requestCompactionEnabled = true, requestCompactionInterval = 17,
            thinkingEnabled = true, reasoningEffort = ReasoningEffort.DEFAULT,
            reasoningCapabilities = ModelReasoningCapabilities(
                supportedEfforts = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH), mandatory = true,
            ),
            customHeaders = listOf(CustomHeader("x-tenant", "fixture")),
            customBody = listOf(CustomBody("temperature", JsonPrimitive(0.3))),
        )
        val summary = RuntimeConfigRepository.contextCompactionSummaryConfig(base)
        assertSummaryOnly(summary)
        assertEquals(base.reasoningCapabilities, summary.reasoningCapabilities)
        assertEquals(base.effectiveReasoningEffort, summary.effectiveReasoningEffort)
        assertEquals(base.thinkingEnabled, summary.thinkingEnabled)
        assertEquals(base, summary.copy(
            terminalTools = true, browserTools = true, deviceDirectTools = true,
            deviceSensitiveReadTools = true, deviceSensitiveActionTools = true, subagentTools = true,
            hostedWebSearchEnabled = true, supportsSearchSuggestions = true,
            autoCompactionEnabled = true, requestCompactionEnabled = true,
        ))
    }

    @Test
    fun summaryConfigPreservesEachSelectedProvidersConnectionAndModelCapabilities() {
        val reasoningModel = model.copy(
            reasoningCapabilitiesOverride = ModelReasoningCapabilities(
                supportedEfforts = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH), mandatory = true,
            ),
            reasoningOverride = true,
            contextWindowOverride = 123_456,
            customHeaders = listOf(CustomHeader("x-model", "model-value")),
            customBody = listOf(CustomBody("top_p", JsonPrimitive(0.8))),
        )
        val providers = listOf(
            provider.copy(
                endpointMode = OpenAiEndpointMode.RESPONSES, hostedWebSearchEnabled = true,
                customHeaders = listOf(CustomHeader("x-provider", "provider-value")),
                customBody = listOf(CustomBody("temperature", JsonPrimitive(0.2))),
            ),
            provider.copy(id = "oauth-summary", authMode = ProviderAuthModes.XAI_GROK),
            AnthropicProviderSetting(
                id = "anthropic-summary", name = "Anthropic", baseUrl = "https://anthropic.invalid/v1",
                apiKey = "anthropic-fixture", anthropicVersion = "fixture-version",
            ),
            GeminiProviderSetting(
                id = "vertex-summary", name = "Vertex", baseUrl = "https://vertex.invalid/v1beta1",
                apiKey = "vertex-fixture", endpointMode = GeminiEndpointMode.VERTEX_AI,
                vertexProject = "fixture-project", vertexLocation = "us-central1",
            ),
        ).map { it.withModels(listOf(reasoningModel)) }
        for (chosen in providers) {
            val resolved = requireNotNull(resolve(selection.copy(providerId = chosen.id), providers))
            val base = RuntimeConfigRepository.buildRuntimeConfig(chosen, reasoningModel)
            val summary = RuntimeConfigRepository.contextCompactionSummaryConfig(
                RuntimeConfigRepository.buildRuntimeConfig(resolved.provider, resolved.model),
            )
            assertSummaryOnly(summary)
            assertEquals(base, summary.copy(
                terminalTools = base.terminalTools, browserTools = base.browserTools,
                deviceDirectTools = base.deviceDirectTools,
                deviceSensitiveReadTools = base.deviceSensitiveReadTools,
                deviceSensitiveActionTools = base.deviceSensitiveActionTools,
                subagentTools = base.subagentTools, hostedWebSearchEnabled = base.hostedWebSearchEnabled,
                supportsSearchSuggestions = base.supportsSearchSuggestions,
                autoCompactionEnabled = base.autoCompactionEnabled,
                requestCompactionEnabled = base.requestCompactionEnabled,
            ))
            assertEquals(123_456, summary.contextWindow)
            assertEquals(ReasoningEffort.DEFAULT, summary.effectiveReasoningEffort)
            assertNotNull(summary.reasoningCapabilities)
        }
    }

    private fun resolve(settings: ContextCompactionSettings, providers: List<ProviderSetting>) =
        RuntimeConfigRepository.resolveContextCompactionModel(settings, providers)

    private fun assertUnavailable(settings: ContextCompactionSettings, providers: List<ProviderSetting>) {
        val failure = try {
            resolve(settings, providers)
            throw AssertionError("Expected COMPACTION_MODEL_UNAVAILABLE for $settings")
        } catch (failure: AgentModelFailure) {
            failure
        }
        assertEquals("COMPACTION_MODEL_UNAVAILABLE", failure.code)
        assertFalse(failure.retryable)
        assertTrue(failure.message.orEmpty().contains("上下文压缩执行模型不可用"))
        assertTrue(failure.message.orEmpty().contains("不会静默回退"))
    }

    private fun assertSummaryOnly(config: AgentModelClient.ModelConfig) {
        assertFalse(config.terminalTools)
        assertFalse(config.browserTools)
        assertFalse(config.deviceDirectTools)
        assertFalse(config.deviceSensitiveReadTools)
        assertFalse(config.deviceSensitiveActionTools)
        assertFalse(config.subagentTools)
        assertFalse(config.hostedWebSearchEnabled)
        assertFalse(config.supportsSearchSuggestions)
        assertFalse(config.autoCompactionEnabled)
        assertFalse(config.requestCompactionEnabled)
    }
}

/** Repository wiring regressions; this suite does not perform live model requests. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RuntimeConfigRepositoryContextCompactionIntegrationTest {
    private lateinit var preferences: SharedPreferences
    private var savedLocalPreferences: Any? = null
    private val model = Model(id = "summary-local-model", modelId = "custom/Case:preview", displayName = "Summary")
    private val provider = OpenAiCompatibleProviderSetting(
        id = "summary-config-provider", name = "Summary", baseUrl = "https://example.invalid/v1", apiKey = "fixture",
        models = listOf(model),
    )

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        preferences = context.getSharedPreferences("runtime-context-compaction-test", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        savedLocalPreferences = localPreferencesField().get(Prefs)
        localPreferencesField().set(Prefs, preferences)
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        SettingsDataStore.init(context)
        ProviderRepository.init(context)
        runBlocking { SettingsDataStore.setContextCompactionSettings(ContextCompactionSettings()) }
    }

    @After
    fun tearDown() {
        localPreferencesField().set(Prefs, savedLocalPreferences)
        EtaDatabase.closeForTests()
    }

    @Test
    fun unselectedReturnsNullWithoutRepairingMainSelectionOrCreatingProviders() = runBlocking {
        SettingsDataStore.setSelection("stale-main-provider", "stale-main-model")
        val before = SettingsDataStore.settings()
        assertTrue(ProviderRepository.allProviders().isEmpty())
        assertNull(RuntimeConfigRepository.contextCompactionRuntimeConfig())
        assertEquals(before, SettingsDataStore.settings())
        assertTrue(ProviderRepository.allProviders().isEmpty())
    }

    @Test
    fun selectedConfigIsSummaryOnlyAndDoesNotRepairOrChangeMainSelectionOrCountTarget() = runBlocking {
        ProviderRepository.addProvider(provider)
        SettingsDataStore.setSelection("stale-main-provider", "stale-main-model")
        val execution = ContextCompactionSettings(providerId = provider.id, modelId = model.id)
        SettingsDataStore.setContextCompactionSettings(execution)
        val countTarget = RequestCompactionTarget(providerId = "different-count-provider", modelId = "count-api-model")
        assertTrue(Prefs.setRequestCompactionSettings(true, 7, target = countTarget))
        val before = SettingsDataStore.settings()
        val prefsBefore = preferences.all.toMap()
        val providersBefore = ProviderRepository.allProviders()

        val config = requireNotNull(RuntimeConfigRepository.contextCompactionRuntimeConfig())

        assertEquals(provider.id, config.providerId)
        assertEquals(model.modelId, config.model)
        assertFalse(config.browserTools)
        assertFalse(config.deviceDirectTools)
        assertFalse(config.subagentTools)
        assertFalse(config.autoCompactionEnabled)
        assertFalse(config.requestCompactionEnabled)
        assertEquals(7, config.requestCompactionInterval)
        assertEquals(before, SettingsDataStore.settings())
        assertEquals(prefsBefore, preferences.all)
        assertEquals(providersBefore, ProviderRepository.allProviders())
        assertEquals(execution, SettingsDataStore.contextCompactionSettings())
        assertEquals(countTarget, Prefs.requestCompactionTarget())
        assertTrue(Prefs.requestCompactionTargetMatches(countTarget.providerId, countTarget.modelId))
        assertFalse(Prefs.requestCompactionTargetMatches(provider.id, model.modelId))
    }

    @Test
    fun unavailableExecutionSelectionThrowsWithoutRepairingEitherSelectionOrCountTarget() = runBlocking {
        ProviderRepository.addProvider(provider)
        SettingsDataStore.setSelection("stale-main-provider", "stale-main-model")
        val countTarget = RequestCompactionTarget(providerId = provider.id, modelId = model.modelId)
        assertTrue(Prefs.setRequestCompactionSettings(true, 3, target = countTarget))
        val before = SettingsDataStore.settings()
        val prefsBefore = preferences.all.toMap()
        for (execution in listOf(
            ContextCompactionSettings(providerId = "deleted", modelId = model.id),
            ContextCompactionSettings(providerId = provider.id, modelId = "deleted"),
            ContextCompactionSettings(providerId = provider.id),
            ContextCompactionSettings(modelId = model.id),
        )) {
            SettingsDataStore.setContextCompactionSettings(execution)
            val failure = try {
                RuntimeConfigRepository.contextCompactionRuntimeConfig()
                throw AssertionError("Expected unavailable execution model")
            } catch (failure: AgentModelFailure) {
                failure
            }
            assertEquals("COMPACTION_MODEL_UNAVAILABLE", failure.code)
            assertFalse(failure.retryable)
            assertEquals(before, SettingsDataStore.settings())
            assertEquals(execution, SettingsDataStore.contextCompactionSettings())
            assertEquals(prefsBefore, preferences.all)
            assertEquals(countTarget, Prefs.requestCompactionTarget())
            assertTrue(Prefs.requestCompactionTargetMatches(provider.id, model.modelId))
        }
    }

    private fun localPreferencesField() = Prefs::class.java.getDeclaredField("localAgent")
        .apply { isAccessible = true }
}
