package io.github.mangi.eta.data.db

import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.repository.backup.EtaBackupDocument
import io.github.mangi.eta.data.repository.backup.EtaBackupProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ResponsesTurnLimitPersistenceTest {
    @Test
    fun modelOptInSurvivesRoomEntityMappingsAndBackupSerialization() {
        for (enabled in listOf(false, true)) {
            val model = Model(
                id = "local-xingchi", modelId = "xingchi-standalone", displayName = "xingchi",
                createdAt = 1L, responsesTurnLimitEnabled = enabled,
            )
            val provider = OpenAiCompatibleProviderSetting(
                id = "magpie", name = "Magpie", baseUrl = "https://example.invalid/v1",
                models = listOf(model), endpointMode = OpenAiEndpointMode.RESPONSES,
            )
            val stored = EtaBackupProvider(provider.toEntity(), provider.toModelEntities())
            assertEquals(enabled, stored.models.single().responsesTurnLimitEnabled)
            val backup = EtaBackupDocument(exportedAt = 1L, providers = listOf(stored))
            val restored = Json.decodeFromString<EtaBackupDocument>(Json.encodeToString(backup))
            assertEquals(backup, restored)
            val restoredProvider = restored.providers.single().let {
                ProviderWithModels(it.provider, it.models).toDomain()
            }
            assertEquals(model, restoredProvider.models.single())
        }
    }

    @Test
    fun oldBackupModelEntityDefaultsToNoOptIn() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "magpie", name = "Magpie", baseUrl = "https://example.invalid/v1",
            models = listOf(Model(
                id = "local", modelId = "gpt-6.1-sol", displayName = "Default",
                responsesTurnLimitEnabled = true,
            )),
        )
        val fields = Json.parseToJsonElement(Json.encodeToString(provider.toModelEntities().single())).jsonObject
        val legacy = JsonObject(fields.filterKeys { it != "responsesTurnLimitEnabled" })
        val restored = Json.decodeFromString<ProviderModelEntity>(legacy.toString())
        assertFalse(restored.responsesTurnLimitEnabled)
        assertFalse(ProviderWithModels(provider.toEntity(), listOf(restored)).toDomain().models.single().responsesTurnLimitEnabled)
    }
}
