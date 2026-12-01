package io.github.mangi.eta.data.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompactionSettingsTest {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    @Test
    fun noCustomSelectionIsTheBackwardCompatibleDefault() {
        val settings = ContextCompactionSettings()

        assertNull(settings.providerId)
        assertNull(settings.modelId)
        assertTrue(settings.followsMainModel)
        assertFalse(settings.hasCompleteSelection)
        assertEquals(settings, json.decodeFromString<ContextCompactionSettings>("{}"))
    }

    @Test
    fun serializationStoresOnlyProviderAndLocalModelIdentity() {
        val settings = ContextCompactionSettings(providerId = "provider-id", modelId = "local-row-id")
        val encoded = json.encodeToString(settings)

        assertEquals(settings, json.decodeFromString<ContextCompactionSettings>(encoded))
        assertEquals(setOf("providerId", "modelId"), json.parseToJsonElement(encoded).jsonObject.keys)
        assertTrue(settings.hasCompleteSelection)
        assertFalse(settings.followsMainModel)
        assertEquals(
            settings,
            json.decodeFromString<ContextCompactionSettings>(
                """{"providerId":"provider-id","modelId":"local-row-id","futureField":true}""",
            ),
        )
    }

    @Test
    fun invalidPartialOrBlankReferencesAreNotSilentlyConvertedToFollowMain() {
        for (settings in listOf(
            ContextCompactionSettings(providerId = "provider-id"),
            ContextCompactionSettings(modelId = "local-row-id"),
            ContextCompactionSettings(providerId = "", modelId = "local-row-id"),
            ContextCompactionSettings(providerId = "provider-id", modelId = " "),
            ContextCompactionSettings(providerId = "", modelId = ""),
        )) {
            assertFalse(settings.hasCompleteSelection)
            assertFalse(settings.followsMainModel)
            assertEquals(settings, json.decodeFromString<ContextCompactionSettings>(json.encodeToString(settings)))
        }
    }
}
