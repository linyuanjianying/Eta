package io.github.mangi.eta.ui.screens.settings

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import io.github.mangi.eta.R
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34, 36])
class ContextCompactionModelStringsTest {
    @Test
    fun independentExecutorTitleAndDefaultFollowLabelAreLocalized() {
        assertEquals("Context compaction model", context("en-US").getString(R.string.settings_context_compaction_model))
        assertEquals("上下文压缩模型", context("zh-CN").getString(R.string.settings_context_compaction_model))
        assertEquals("上下文壓縮模型", context("zh-TW").getString(R.string.settings_context_compaction_model))
        assertEquals("Context compaction model", context("fr-FR").getString(R.string.settings_context_compaction_model))
        assertEquals("Follow main model", context("en-US").getString(R.string.settings_context_compaction_follow_main))
        assertEquals("跟随主模型", context("zh-CN").getString(R.string.settings_context_compaction_follow_main))
        assertEquals("跟隨主模型", context("zh-TW").getString(R.string.settings_context_compaction_follow_main))
    }

    @Test
    fun allLocalesExplainExecutorScopeActualRunningModelAndNoUnavailableFallback() {
        val expected = listOf(
            listOf("en-US", "Manual and automatic", "does not limit which context", "running session", "no other model"),
            listOf("zh-CN", "手动和自动", "不限制被压缩的上下文", "运行会话实际使用", "不会自动选择其他模型"),
            listOf("zh-TW", "手動和自動", "不限制被壓縮的上下文", "執行中會話實際使用", "不會自動選擇其他模型"),
        )
        expected.forEach { (locale, modes, scope, actualModel, noFallback) ->
            val context = context(locale)
            val scopeHint = context.getString(R.string.settings_context_compaction_scope_hint)
            val followHint = context.getString(R.string.settings_context_compaction_follow_hint)
            assertTrue(scopeHint.contains(modes))
            assertTrue(scopeHint.contains(scope))
            assertTrue(followHint.contains(actualModel))
            assertTrue(followHint.contains(noFallback))
        }
    }

    @Test
    fun unavailableAndProviderModelSummariesFormatCorrectlyWithoutUntranslatedPlaceholders() {
        for ((locale, prefix) in listOf("en-US" to "Unavailable: ", "zh-CN" to "不可用：", "zh-TW" to "無法使用：")) {
            val context = context(locale)
            assertEquals(
                prefix + "provider/local-row",
                context.getString(R.string.settings_context_compaction_unavailable, "provider/local-row"),
            )
            assertEquals(
                "Provider (p-1) / Model (api · local-row)",
                context.getString(R.string.settings_context_compaction_selected, "Provider (p-1)", "Model (api · local-row)"),
            )
            listOf(
                R.string.settings_context_compaction_provider,
                R.string.settings_context_compaction_model_label,
                R.string.settings_context_compaction_not_selected,
                R.string.settings_context_compaction_selection_invalid,
                R.string.settings_context_compaction_loading,
                R.string.settings_context_compaction_read_failed,
                R.string.settings_context_compaction_save_failed,
            ).forEach { id ->
                assertTrue(context.getString(id).isNotBlank())
                assertFalse(context.getString(id).contains("%1$"))
            }
        }
    }

    private fun context(languageTag: String): Context {
        val application = RuntimeEnvironment.getApplication()
        val configuration = Configuration(application.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(languageTag))
        }
        return application.createConfigurationContext(configuration)
    }
}
