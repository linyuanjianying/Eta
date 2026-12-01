package io.github.mangi.eta.ui.screens.settings

import androidx.compose.runtime.saveable.SaverScope
import io.github.mangi.eta.data.model.ContextCompactionSettings
import io.github.mangi.eta.data.model.CustomProviderSetting
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ProviderSetting
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompactionModelSettingsDialogTest {
    private val model = Model(id = "local-row-id", modelId = "vendor/api-model", displayName = "Friendly model")
    private val provider = CustomProviderSetting(
        id = "provider-id",
        name = "Friendly provider",
        baseUrl = "https://example.invalid/v1",
        models = listOf(model),
    )
    private val selection = ContextCompactionSettings(provider.id, model.id)

    @Test
    fun resolvesOnlyTheExactProviderAndLocalRowNotNamesOrApiModelId() {
        val providers = listOf(provider)
        val resolved = providers.findEnabledContextCompactionModel(selection)

        assertEquals(provider, resolved?.provider)
        assertEquals(model, resolved?.model)
        for (invalid in listOf(
            ContextCompactionSettings(provider.name, model.id),
            ContextCompactionSettings(provider.id, model.displayName),
            ContextCompactionSettings(provider.id, model.modelId),
            ContextCompactionSettings("other-provider", model.id),
            ContextCompactionSettings(provider.id, "other-row"),
            ContextCompactionSettings(providerId = provider.id),
            ContextCompactionSettings(modelId = model.id),
            ContextCompactionSettings(),
        )) {
            assertNull(providers.findEnabledContextCompactionModel(invalid))
        }
    }

    @Test
    fun missingOrDisabledSelectionsStayUnavailableEvenIfAnotherProviderHasTheSameRowOrApiName() {
        val draft = ContextCompactionModelSettingsDraft(selection)
        val other = provider.copy(id = "other-provider")
        val unavailableLists: List<List<ProviderSetting>> = listOf(
            listOf(other),
            listOf(provider.copy(isEnabled = false), other),
            listOf(provider.copy(models = listOf(model.copy(isEnabled = false))), other),
            listOf(provider.copy(models = listOf(model.copy(id = "replacement-row"))), other),
            emptyList(),
        )
        for (providers in unavailableLists) {
            assertNull(providers.findEnabledContextCompactionModel(selection))
            assertFalse(draft.canSave(providers))
            assertEquals(selection, draft.settings)
            assertFalse(draft.settings.followsMainModel)
        }
        assertTrue(draft.canSave(listOf(provider)))
    }

    @Test
    fun duplicateLabelsDisambiguateLocalRowsEvenWhenApiNamesAlsoMatch() {
        val models = listOf(model, model.copy(id = "another-row"), model.copy(id = "third-row", modelId = "another-api"))
        val providers = listOf(provider.copy(models = models), provider.copy(id = "another-provider", models = models))
        val providerLabels = providers.map { it.contextCompactionLabel(providers) }
        val modelLabels = models.map { it.contextCompactionLabel(models) }

        assertEquals(2, providerLabels.distinct().size)
        assertEquals(models.size, modelLabels.distinct().size)
        assertEquals("Friendly model (vendor/api-model · local-row-id)", modelLabels[0])
        assertEquals("Friendly model (vendor/api-model · another-row)", modelLabels[1])
        assertEquals("Friendly model (another-api)", modelLabels[2])
        providers.forEach { p ->
            p.models.forEach { m ->
                val resolved = providers.findEnabledContextCompactionModel(ContextCompactionSettings(p.id, m.id))
                assertEquals(p.id, resolved?.provider?.id)
                assertEquals(m.id, resolved?.model?.id)
                assertEquals(p.contextCompactionLabel(providers), resolved?.provider?.contextCompactionLabel(providers))
                assertEquals(m.contextCompactionLabel(models), resolved?.model?.contextCompactionLabel(models))
            }
        }
        assertEquals(providerLabels, providers.map { it.contextCompactionLabel(providers.reversed()) })
        assertEquals(modelLabels, models.map { it.contextCompactionLabel(models.reversed()) })
    }

    @Test
    fun blankLabelsHaveIdentityFallbacksAndDisabledDuplicatesDoNotRenameEnabledChoices() {
        val unnamed = model.copy(displayName = "")
        assertEquals(model.modelId, unnamed.contextCompactionLabel(listOf(unnamed)))
        assertEquals(model.id, unnamed.copy(modelId = "").contextCompactionLabel(emptyList()))
        assertEquals(provider.id, provider.copy(name = "").contextCompactionLabel(emptyList()))
        assertEquals(model.displayName, model.contextCompactionLabel(listOf(model, model.copy(id = "disabled", isEnabled = false))))
        assertEquals(provider.name, provider.contextCompactionLabel(listOf(provider, provider.copy(id = "disabled", isEnabled = false))))
    }

    @Test
    fun providerChangesRequireAnExplicitModelAndFollowMainClearsBothFields() {
        val draft = ContextCompactionModelSettingsDraft(selection)
        val other = provider.copy(id = "another-provider")
        val providers = listOf(provider, other)

        draft.selectProvider(provider.id)
        assertEquals(selection, draft.settings)
        draft.selectProvider(other.id)
        assertEquals(other.id, draft.selectedProviderId)
        assertNull(draft.selectedModelId)
        assertFalse(draft.canSave(providers))
        draft.selectModel(model.modelId)
        assertFalse(draft.canSave(providers))
        draft.selectModel(model.id)
        assertTrue(draft.canSave(providers))
        draft.selectModel(null)
        assertFalse(draft.canSave(providers))
        draft.followMainModel()
        assertEquals(ContextCompactionSettings(), draft.settings)
        assertTrue(draft.canSave(emptyList()))
    }

    @Test
    fun cancelDiscardsDraftAndOldConfirmOrExitCallbacksCannotAffectANewDialog() = runBlocking {
        val editor = ContextCompactionModelSettingsEditor()
        editor.open(selection)
        val discarded = requireNotNull(editor.draft)
        discarded.followMainModel()
        editor.dismiss()
        assertNull(editor.draft)
        assertSame(discarded, editor.retainedDraft)
        var writes = 0
        assertFalse(editor.save(discarded, listOf(provider)) { writes++ })
        editor.open(selection)
        val next = requireNotNull(editor.draft)
        assertNotSame(discarded, next)
        assertEquals(selection, next.settings)
        editor.dismissFinished() // A delayed callback from the preceding closing animation.
        assertSame(next, editor.retainedDraft)
        assertFalse(editor.save(discarded, listOf(provider)) { writes++ })
        assertEquals(0, writes)
        editor.dismiss()
        editor.dismissFinished()
        assertNull(editor.retainedDraft)
    }

    @Test
    fun saveRevalidatesDeletedOrDisabledChoicesWithoutWritingOrChoosingAFallback() = runBlocking {
        val editor = ContextCompactionModelSettingsEditor()
        editor.open(selection)
        val draft = requireNotNull(editor.draft)
        var writes = 0

        assertFalse(editor.save(draft, listOf(provider.copy(isEnabled = false))) { writes++ })
        assertFalse(editor.save(draft, emptyList()) { writes++ })
        assertEquals(0, writes)
        assertSame(draft, editor.draft)
        assertEquals(selection, draft.settings)
        assertFalse(editor.saving)
    }

    @Test
    fun storageFailureKeepsSavedValueAndDraftThenAllowsRetryOrCancel() = runBlocking {
        val editor = ContextCompactionModelSettingsEditor()
        editor.open(selection)
        val draft = requireNotNull(editor.draft)
        draft.followMainModel()
        var persisted = selection

        assertFalse(editor.save(draft, listOf(provider)) { throw IOException("disk full") })
        assertEquals(selection, persisted)
        assertSame(draft, editor.draft)
        assertTrue(draft.saveFailed)
        assertFalse(editor.saving)

        val restored = roundTrip(editor)
        val restoredDraft = requireNotNull(restored.draft)
        assertTrue(restoredDraft.saveFailed)
        assertEquals(ContextCompactionSettings(), restoredDraft.settings)
        assertTrue(restored.save(restoredDraft, emptyList()) { persisted = it })
        assertEquals(ContextCompactionSettings(), persisted)
        assertNull(restored.draft)
        assertFalse(restored.saving)
        assertFalse(restoredDraft.saveFailed)
    }

    @Test
    fun inFlightSaveBlocksDoubleSaveAndDismissButRecreationDoesNotReplayOrStaySaving() = runBlocking {
        val editor = ContextCompactionModelSettingsEditor()
        editor.open(selection)
        val draft = requireNotNull(editor.draft)
        val finish = CompletableDeferred<Unit>()
        var writes = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            editor.save(draft, listOf(provider)) {
                writes++
                finish.await()
            }
        }
        assertTrue(editor.saving)
        editor.dismiss()
        editor.open(ContextCompactionSettings())
        draft.followMainModel() // A late callback from a dropdown opened before Save.
        draft.selectProvider("late-provider")
        draft.selectModel("late-row")
        assertEquals(selection, draft.settings)
        assertSame(draft, editor.draft)
        assertFalse(editor.save(draft, listOf(provider)) { writes++ })

        val recreated = roundTrip(editor)
        assertFalse(recreated.saving)
        assertEquals(selection, recreated.draft?.settings)
        assertEquals(1, writes)
        job.cancelAndJoin() // The old page's rememberCoroutineScope was cancelled by recreation.
        assertFalse(editor.saving)
        assertFalse(draft.saveFailed)
        assertSame(draft, editor.draft)
        assertTrue(recreated.save(requireNotNull(recreated.draft), listOf(provider)) { writes++ })
        assertEquals(2, writes)
        assertNull(recreated.draft)
    }

    @Test
    fun successfulSaveClosesOnlyAfterPersistenceCompletes() = runBlocking {
        val editor = ContextCompactionModelSettingsEditor()
        editor.open(selection)
        val draft = requireNotNull(editor.draft)
        val finish = CompletableDeferred<Unit>()
        var persisted = ContextCompactionSettings()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            assertTrue(editor.save(draft, listOf(provider)) {
                finish.await()
                persisted = it
            })
        }
        assertSame(draft, editor.draft)
        assertEquals(ContextCompactionSettings(), persisted)
        finish.complete(Unit)
        job.join()
        assertEquals(selection, persisted)
        assertNull(editor.draft)
        assertSame(draft, editor.retainedDraft)
        editor.dismissFinished()
        assertNull(editor.retainedDraft)
    }

    @Test
    fun cancellationIsRethrownAndDoesNotBecomeASaveFailure() = runBlocking {
        val editor = ContextCompactionModelSettingsEditor()
        editor.open(selection)
        val draft = requireNotNull(editor.draft)
        try {
            editor.save(draft, listOf(provider)) { throw CancellationException("page disposed") }
            throw AssertionError("Expected cancellation")
        } catch (_: CancellationException) {
            assertSame(draft, editor.draft)
            assertFalse(editor.saving)
            assertFalse(draft.saveFailed)
        }
    }

    @Test
    fun saverPreservesNullVersusBlankPartialReferencesAndDoesNotRestoreClosedDrafts() {
        for (settings in listOf(
            ContextCompactionSettings(),
            ContextCompactionSettings(providerId = provider.id),
            ContextCompactionSettings(modelId = model.id),
            ContextCompactionSettings(providerId = "", modelId = ""),
            selection,
        )) {
            val editor = ContextCompactionModelSettingsEditor()
            editor.open(settings)
            val restored = roundTrip(editor)
            assertEquals(settings, restored.draft?.settings)
            assertSame(restored.draft, restored.retainedDraft)
            assertFalse(restored.saving)
            editor.dismiss()
            assertNull(roundTrip(editor).draft)
        }
    }

    private fun roundTrip(editor: ContextCompactionModelSettingsEditor): ContextCompactionModelSettingsEditor {
        val saved = with(ContextCompactionModelSettingsEditor.Saver) {
            SaverScope { true }.save(editor)
        }
        return requireNotNull(ContextCompactionModelSettingsEditor.Saver.restore(requireNotNull(saved)))
    }
}
