package io.github.mangi.eta.data.datastore

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.mangi.eta.data.model.ContextCompactionSettings
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34, 36])
class ContextCompactionSettingsDataStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val storeField = SettingsDataStore::class.java.getDeclaredField("dataStore").apply { isAccessible = true }
    private val cacheField = SettingsDataStore::class.java.getDeclaredField("cachedSettings").apply { isAccessible = true }
    private val executionKey = stringPreferencesKey("context_compaction_execution_v1")
    private val selection = ContextCompactionSettings(providerId = "provider-id", modelId = "local-row-id")
    private var previousStore: Any? = null
    private var previousCache: Any? = null
    private lateinit var store: DataStore<Preferences>
    private lateinit var scope: CoroutineScope
    private lateinit var file: File

    @Before
    fun setUp() {
        previousStore = storeField.get(SettingsDataStore)
        previousCache = cacheField.get(SettingsDataStore)
        file = File(temporaryFolder.root, "summary-execution.preferences_pb")
        startStore()
    }

    @After
    fun tearDown() = runBlocking {
        scope.coroutineContext[Job]?.cancelAndJoin()
        storeField.set(SettingsDataStore, previousStore)
        cacheField.set(SettingsDataStore, previousCache)
    }

    @Test
    fun absentVersionedExecutionKeyDoesNotMigrateWithdrawnSettings() = runBlocking {
        val legacyKey = stringPreferencesKey("context_compaction_settings_v1")
        val legacyJson = """{"providerId":"legacy-provider","modelId":"legacy-model"}"""
        store.edit {
            it[legacyKey] = legacyJson
            it[stringPreferencesKey("context_compaction_v1")] = legacyJson
        }
        val before = store.data.first().asMap()

        assertEquals(ContextCompactionSettings(), SettingsDataStore.contextCompactionSettings())
        assertEquals(ContextCompactionSettings(), SettingsDataStore.contextCompactionSettingsFlow().first())
        assertEquals(before, store.data.first().asMap())
        assertFalse(store.data.first().contains(executionKey))
    }

    @Test
    fun writesOnlyTheNewExecutionKeyAndNeverChangesMainSelectionOrOtherSettings() = runBlocking {
        SettingsDataStore.setSelection("main-provider", "main-local-row")
        SettingsDataStore.setMemoryEnabled(false)
        val unrelatedKey = stringPreferencesKey("unrelated-settings-fixture")
        store.edit { it[unrelatedKey] = "leave-this-alone" }
        val beforeSettings = SettingsDataStore.settings()
        val beforePreferences = store.data.first().asMap()

        SettingsDataStore.setContextCompactionSettings(selection)

        assertEquals(selection, SettingsDataStore.contextCompactionSettings())
        assertEquals(selection, SettingsDataStore.contextCompactionSettingsFlow().first())
        assertEquals(beforeSettings, SettingsDataStore.settings())
        val after = store.data.first()
        assertEquals(beforePreferences, after.asMap().filterKeys { it != executionKey })
        assertEquals(setOf(executionKey), after.asMap().keys - beforePreferences.keys)
        assertEquals(selection, Json.decodeFromString<ContextCompactionSettings>(requireNotNull(after[executionKey])))
        assertTrue(requireNotNull(after[executionKey]).contains("local-row-id"))
    }

    @Test
    fun anActiveFlowCollectorObservesTheCommittedExecutionSelection() = runBlocking {
        val initialEmission = CompletableDeferred<Unit>()
        val observed = async {
            withTimeout(5_000) {
                SettingsDataStore.contextCompactionSettingsFlow()
                    .onEach { initialEmission.complete(Unit) }
                    .take(2)
                    .toList()
            }
        }
        initialEmission.await()
        SettingsDataStore.setContextCompactionSettings(selection)

        assertEquals(listOf(ContextCompactionSettings(), selection), observed.await())
    }

    @Test
    fun selectionAndExplicitFollowSurviveAFreshStoreInstance() = runBlocking {
        SettingsDataStore.setContextCompactionSettings(selection)
        restartStore()
        assertEquals(selection, SettingsDataStore.contextCompactionSettings())

        SettingsDataStore.setContextCompactionSettings(ContextCompactionSettings())
        restartStore()
        assertEquals(ContextCompactionSettings(), SettingsDataStore.contextCompactionSettings())
    }

    @Test
    fun preservesPartialBlankAndDanglingReferencesInsteadOfFallingBack() = runBlocking {
        for (settings in listOf(
            ContextCompactionSettings(providerId = "deleted-provider", modelId = "deleted-row"),
            ContextCompactionSettings(providerId = "provider-only"),
            ContextCompactionSettings(modelId = "row-only"),
            ContextCompactionSettings(providerId = "", modelId = ""),
            ContextCompactionSettings(providerId = "provider-id", modelId = " "),
        )) {
            SettingsDataStore.setContextCompactionSettings(settings)
            assertEquals(settings, SettingsDataStore.contextCompactionSettings())
            assertFalse(SettingsDataStore.contextCompactionSettings().followsMainModel)
        }
    }

    @Test
    fun ignoresFutureJsonFieldsWithoutMutatingTheStoredValue() = runBlocking {
        val raw = """{"providerId":"provider-id","modelId":"local-row-id","futureOption":{"enabled":true}}"""
        store.edit { it[executionKey] = raw }

        assertEquals(selection, SettingsDataStore.contextCompactionSettings())
        assertEquals(raw, store.data.first()[executionKey])
    }

    @Test
    fun corruptExecutionJsonIsReportedNotTreatedAsAnUnselectedMainModel() = runBlocking {
        val raw = "{broken-json"
        store.edit { it[executionKey] = raw }
        try {
            SettingsDataStore.contextCompactionSettings()
            throw AssertionError("Expected corrupt settings to be reported")
        } catch (_: SerializationException) {
            assertEquals(raw, store.data.first()[executionKey])
        }
    }

    @Test
    fun readFailureIsReportedNotTreatedAsFollowMain() = runBlocking {
        val failure = IOException("unreadable preference storage")
        storeField.set(SettingsDataStore, object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { throw failure }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw failure
        })

        try {
            SettingsDataStore.contextCompactionSettings()
            throw AssertionError("Expected storage read failure")
        } catch (actual: IOException) {
            assertEquals(failure, actual)
        }
    }

    @Test
    fun failedWritePropagatesAndLeavesPreviousSelectionAndAllPreferencesUntouched() = runBlocking {
        SettingsDataStore.setContextCompactionSettings(selection)
        val before = store.data.first().asMap()
        val backing = store
        storeField.set(SettingsDataStore, object : DataStore<Preferences> {
            override val data: Flow<Preferences> = backing.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                throw IOException("disk full")
        })

        try {
            SettingsDataStore.setContextCompactionSettings(ContextCompactionSettings())
            throw AssertionError("Expected storage write failure")
        } catch (_: IOException) {
            assertEquals(selection, SettingsDataStore.contextCompactionSettings())
            assertEquals(before, backing.data.first().asMap())
        }
    }

    private fun startStore() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
        storeField.set(SettingsDataStore, store)
    }

    private suspend fun restartStore() {
        scope.coroutineContext[Job]?.cancelAndJoin()
        startStore()
    }
}
