package io.github.mangi.eta.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.ContextCompactionSettings
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ProviderModel
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import kotlinx.coroutines.CancellationException
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** This picker uses provider.id + local Model.id, independently of the request-count target. */
internal fun List<ProviderSetting>.findEnabledContextCompactionModel(
    settings: ContextCompactionSettings,
): ProviderModel? {
    if (!settings.hasCompleteSelection) return null
    val provider = firstOrNull { it.isEnabled && it.id == settings.providerId } ?: return null
    val model = provider.models.firstOrNull { it.isEnabled && it.id == settings.modelId } ?: return null
    return ProviderModel(provider, model)
}

internal fun ProviderSetting.contextCompactionLabel(providers: List<ProviderSetting>): String {
    val label = name.ifBlank { id }
    return if (providers.count { it.isEnabled && it.name.ifBlank { it.id } == label } > 1) {
        "$label ($id)"
    } else {
        label
    }
}

internal fun Model.contextCompactionLabel(models: List<Model>): String {
    val label = displayName.ifBlank { modelId.ifBlank { id } }
    val matchingNames = models.filter {
        it.isEnabled && it.displayName.ifBlank { it.modelId.ifBlank { it.id } } == label
    }
    if (matchingNames.size <= 1) return label
    val apiLabel = modelId.ifBlank { id }
    // Two local rows may have both the same display name and the same API name.
    return if (matchingNames.count { it.modelId.ifBlank { it.id } == apiLabel } > 1) {
        "$label ($apiLabel · $id)"
    } else {
        "$label ($apiLabel)"
    }
}

internal sealed interface ContextCompactionSettingsLoadState {
    data object Loading : ContextCompactionSettingsLoadState
    data class Ready(val settings: ContextCompactionSettings) : ContextCompactionSettingsLoadState
    data object Failed : ContextCompactionSettingsLoadState
}

/** An isolated draft; no picker action writes settings or changes the main model. */
internal class ContextCompactionModelSettingsDraft(
    settings: ContextCompactionSettings,
    saveFailed: Boolean = false,
) {
    var selectedProviderId by mutableStateOf(settings.providerId)
        private set
    var selectedModelId by mutableStateOf(settings.modelId)
        private set
    var saveFailed by mutableStateOf(saveFailed)
        internal set
    // Checked by mutation methods as well as the UI: an already-open dropdown may deliver a
    // callback before recomposition disables its controls. This transient lock is never restored.
    internal var editingLocked = false

    val settings: ContextCompactionSettings
        get() = ContextCompactionSettings(selectedProviderId, selectedModelId)

    fun selectProvider(id: String?) {
        if (editingLocked) return
        if (id == null) {
            followMainModel()
        } else if (selectedProviderId != id) {
            selectedProviderId = id
            selectedModelId = null
            saveFailed = false
        }
    }

    fun selectModel(id: String?) {
        if (editingLocked) return
        selectedModelId = id
        saveFailed = false
    }

    fun followMainModel() {
        if (editingLocked) return
        selectedProviderId = null
        selectedModelId = null
        saveFailed = false
    }

    fun canSave(providers: List<ProviderSetting>): Boolean =
        settings.followsMainModel || providers.findEnabledContextCompactionModel(settings) != null
}

/**
 * Page-owned dialog lifecycle. Save publishes nothing optimistically, retains the draft on failure,
 * and ignores callbacks from closed/replaced drafts. Only the draft is saveable: a recreated page
 * may retry an interrupted write, but must not restore a permanently stuck "saving" flag or replay it.
 */
internal class ContextCompactionModelSettingsEditor(
    initialDraft: ContextCompactionModelSettingsDraft? = null,
) {
    var draft by mutableStateOf(initialDraft)
        private set
    var retainedDraft by mutableStateOf(initialDraft)
        private set
    var saving by mutableStateOf(false)
        private set

    fun open(settings: ContextCompactionSettings) {
        if (saving || draft != null) return
        val next = ContextCompactionModelSettingsDraft(settings)
        retainedDraft = next
        draft = next
    }

    fun dismiss() {
        if (!saving) draft = null
    }

    fun dismissFinished() {
        if (draft == null) retainedDraft = null
    }

    suspend fun save(
        candidate: ContextCompactionModelSettingsDraft,
        providers: List<ProviderSetting>,
        persist: suspend (ContextCompactionSettings) -> Unit,
    ): Boolean {
        if (saving || draft !== candidate || !candidate.canSave(providers)) return false
        val settings = candidate.settings
        saving = true
        candidate.editingLocked = true
        candidate.saveFailed = false
        return try {
            persist(settings)
            if (draft === candidate) draft = null
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (draft === candidate) candidate.saveFailed = true
            false
        } finally {
            candidate.editingLocked = false
            saving = false
        }
    }

    companion object {
        val Saver = listSaver<ContextCompactionModelSettingsEditor, Any>(
            save = { editor ->
                val draft = editor.draft
                if (draft == null) {
                    listOf(false)
                } else {
                    listOf(
                        true,
                        draft.selectedProviderId != null,
                        draft.selectedProviderId.orEmpty(),
                        draft.selectedModelId != null,
                        draft.selectedModelId.orEmpty(),
                        draft.saveFailed,
                    )
                }
            },
            restore = { values ->
                ContextCompactionModelSettingsEditor(
                    initialDraft = if (values[0] as Boolean) {
                        ContextCompactionModelSettingsDraft(
                            settings = ContextCompactionSettings(
                                providerId = if (values[1] as Boolean) values[2] as String else null,
                                modelId = if (values[3] as Boolean) values[4] as String else null,
                            ),
                            saveFailed = values[5] as Boolean,
                        )
                    } else {
                        null
                    },
                )
            },
        )
    }
}

@Composable
internal fun ContextCompactionModelSettingsDialog(
    show: Boolean,
    draft: ContextCompactionModelSettingsDraft?,
    providers: List<ProviderSetting>,
    saving: Boolean,
    onDismiss: () -> Unit,
    onDismissFinished: () -> Unit,
    onSave: (ContextCompactionModelSettingsDraft) -> Unit,
) {
    // Stay composed and retain the closing draft until the GlassDialog exit animation finishes.
    GlassDialog(
        show = show,
        backdrop = currentGlassOverlayBackdrop(),
        title = stringResource(R.string.settings_context_compaction_model),
        onDismissRequest = { if (!saving) onDismiss() },
        onDismissFinished = onDismissFinished,
    ) {
        if (draft != null) {
            val canSave = draft.canSave(providers)
            Column(modifier = Modifier.fillMaxWidth().heightIn(max = 540.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ContextCompactionHint(stringResource(R.string.settings_context_compaction_scope_hint))
                    ContextCompactionExecutionPicker(providers = providers, draft = draft, enabled = !saving)
                    ContextCompactionHint(stringResource(R.string.settings_context_compaction_follow_hint))
                    if (!canSave) {
                        ContextCompactionHint(
                            stringResource(R.string.settings_context_compaction_selection_invalid),
                            isError = true,
                        )
                    }
                    if (draft.saveFailed) {
                        ContextCompactionHint(
                            stringResource(R.string.settings_context_compaction_save_failed),
                            isError = true,
                        )
                    }
                }
                DialogActions(
                    confirmText = stringResource(R.string.action_save),
                    confirmEnabled = show && !saving && canSave,
                    cancelEnabled = !saving,
                    onCancel = { if (show && !saving) onDismiss() },
                    onConfirm = {
                        if (show && !saving && draft.canSave(providers)) onSave(draft)
                    },
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
        }
    }
}

@Composable
private fun ContextCompactionExecutionPicker(
    providers: List<ProviderSetting>,
    draft: ContextCompactionModelSettingsDraft,
    enabled: Boolean,
) {
    val enabledProviders = providers.filter { it.isEnabled && it.id.isNotBlank() }
        .sortedWith(compareBy<ProviderSetting> { it.sortOrder }.thenBy { it.id })
    val referencedProvider = providers.firstOrNull { it.id == draft.selectedProviderId }
    val selectedProvider = enabledProviders.firstOrNull { it.id == draft.selectedProviderId }
    val providerUnavailable = draft.selectedProviderId != null && selectedProvider == null
    val enabledModels = selectedProvider?.models.orEmpty().filter { it.isEnabled && it.id.isNotBlank() }
        .sortedWith(compareBy<Model> { it.sortOrder }.thenBy { it.id })
    val selectedModel = enabledModels.firstOrNull { it.id == draft.selectedModelId }
    val modelUnavailable = draft.selectedModelId != null && selectedModel == null
    val followLabel = stringResource(R.string.settings_context_compaction_follow_main)
    val noneLabel = stringResource(R.string.settings_context_compaction_not_selected)
    val unavailableProvider = stringResource(
        R.string.settings_context_compaction_unavailable,
        referencedProvider?.contextCompactionLabel(providers) ?: draft.selectedProviderId.orEmpty(),
    )
    val unavailableModel = stringResource(
        R.string.settings_context_compaction_unavailable,
        referencedProvider?.let { provider ->
            provider.models.firstOrNull { it.id == draft.selectedModelId }?.contextCompactionLabel(provider.models)
        } ?: draft.selectedModelId.orEmpty(),
    )
    val providerItems = buildList {
        add(followLabel)
        if (providerUnavailable) add(unavailableProvider)
        addAll(enabledProviders.map { it.contextCompactionLabel(enabledProviders) })
    }
    val providerSelectedIndex = when {
        draft.selectedProviderId == null -> 0
        providerUnavailable -> 1
        else -> enabledProviders.indexOfFirst { it.id == draft.selectedProviderId } + 1
    }
    val modelItems = buildList {
        add(noneLabel)
        if (modelUnavailable) add(unavailableModel)
        addAll(enabledModels.map { it.contextCompactionLabel(enabledModels) })
    }
    val modelSelectedIndex = when {
        draft.selectedModelId == null -> 0
        modelUnavailable -> 1
        else -> enabledModels.indexOfFirst { it.id == draft.selectedModelId } + 1
    }

    GlassDropdownPreference(
        title = stringResource(R.string.settings_context_compaction_provider),
        items = providerItems,
        selectedIndex = providerSelectedIndex,
        backdrop = currentGlassOverlayBackdrop(),
        enabled = enabled,
        onSelectedIndexChange = { index ->
            if (enabled) {
                when {
                    index == 0 -> draft.followMainModel()
                    providerUnavailable && index == 1 -> Unit
                    else -> enabledProviders.getOrNull(index - 1 - if (providerUnavailable) 1 else 0)
                        ?.let { draft.selectProvider(it.id) }
                }
            }
        },
    )
    GlassDropdownPreference(
        title = stringResource(R.string.settings_context_compaction_model_label),
        items = modelItems,
        selectedIndex = modelSelectedIndex,
        backdrop = currentGlassOverlayBackdrop(),
        enabled = enabled && selectedProvider != null,
        onSelectedIndexChange = { index ->
            if (enabled && selectedProvider != null) {
                when {
                    index == 0 -> draft.selectModel(null)
                    modelUnavailable && index == 1 -> Unit
                    else -> enabledModels.getOrNull(index - 1 - if (modelUnavailable) 1 else 0)
                        ?.let { draft.selectModel(it.id) }
                }
            }
        },
    )
    val settings = draft.settings
    val resolved = providers.findEnabledContextCompactionModel(settings)
    ContextCompactionHint(
        when {
            settings.followsMainModel -> followLabel
            resolved != null -> stringResource(
                R.string.settings_context_compaction_selected,
                resolved.provider.contextCompactionLabel(providers),
                resolved.model.contextCompactionLabel(resolved.provider.models),
            )
            else -> stringResource(
                R.string.settings_context_compaction_unavailable,
                listOfNotNull(draft.selectedProviderId, draft.selectedModelId).joinToString(" / "),
            )
        },
        isError = !settings.followsMainModel && resolved == null,
    )
    BasicComponent(
        title = followLabel,
        enabled = enabled && !settings.followsMainModel,
        onClick = { if (enabled) draft.followMainModel() },
    )
}

@Composable
private fun ContextCompactionHint(text: String, isError: Boolean = false) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote2,
        color = if (isError) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
