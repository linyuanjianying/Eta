package io.github.mangi.eta.agent.runtime

import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.subagent.SubagentExecutor
import io.github.mangi.eta.agent.subagent.SubagentSessionStore
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.runtime.archive.AgentRunCheckpointStore
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.config.RequestCompactionTarget
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.ContextCompactionSettings
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentRuntimeCompactionExecutorTest {
    private val context = RuntimeEnvironment.getApplication()
    private val runIds = mutableListOf<String>()

    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        AgentMemoryRepository.init(context)
        McpServerRepository.init(context)
        ProviderRepository.init(context)
        TerminalRuntime.initialize(context)
        runBlocking { SettingsDataStore.setContextCompactionSettings(ContextCompactionSettings()) }
    }

    @After
    fun tearDown() {
        runIds.forEach { AgentRunCheckpointStore.remove(context, it) }
        runBlocking { SettingsDataStore.setContextCompactionSettings(ContextCompactionSettings()) }
        EtaDatabase.closeForTests()
    }

    @Test
    fun productionResolverRoutesManualSummaryToBAndKeepsAdjacentChatsOnA() = withServer { baseUrl, bodies ->
        selectSummaryProvider(baseUrl)
        val config = chatConfig(baseUrl)
        val executor = executor()
        assertTrue(execute(executor, "before", config).result.ok)
        val compacted = execute(executor, "compact", config, operation = AgentRuntimeWire.OP_COMPACT)
        assertTrue(compacted.result.error.orEmpty(), compacted.result.ok)
        assertTrue(execute(executor, "after", config, history = compacted.result.contextSnapshot!!.messages).result.ok)

        assertEquals(listOf("main-chat-model", "summary-model", "main-chat-model"), bodies.map { it.getString("model") })
        assertTrue(bodies.first().toString().contains("PRIVATE_MAIN_PREFIX"))
        assertFalse(bodies[1].has("tools"))
        assertFalse(bodies[1].toString().contains("PRIVATE_MAIN_PREFIX"))
        assertTrue(compacted.result.transcript.isEmpty())
        assertTrue(compacted.result.contextSnapshot!!.messages.any { it.contextSummary })
    }

    @Test
    fun unselectedSummaryFollowsTheRequestModelNotTheDifferentGlobalSelection() = withServer { baseUrl, bodies ->
        val selected = selectSummaryProvider(baseUrl)
        runBlocking {
            SettingsDataStore.setContextCompactionSettings(ContextCompactionSettings())
            RuntimeConfigRepository.setSelectedProviderId(selected.id)
            RuntimeConfigRepository.setSelectedModelId(selected.models.single().id)
        }
        assertEquals("summary-model", runBlocking { RuntimeConfigRepository.currentRuntimeConfig() }!!.model)
        val config = chatConfig(baseUrl)
        val result = execute(executor(), "follow-actual", config, operation = AgentRuntimeWire.OP_COMPACT)
        assertTrue(result.result.error.orEmpty(), result.result.ok)
        assertEquals(listOf("main-chat-model"), bodies.map { it.getString("model") })
        assertTrue(bodies.single().getJSONArray("tools").length() > 0)
        assertEquals("none", bodies.single().getString("tool_choice"))
        assertTrue(bodies.single().toString().contains("PRIVATE_MAIN_PREFIX"))
    }

    @Test
    fun invalidSelectedModelDoesNotAffectOrdinaryChatButManualCompactionFailsClosed() = withServer { baseUrl, bodies ->
        runBlocking {
            SettingsDataStore.setContextCompactionSettings(ContextCompactionSettings("missing-provider", "missing-model"))
        }
        val events = mutableListOf<AgentEvent>()
        val executor = executor(events = events)
        val config = chatConfig(baseUrl)
        val chat = execute(executor, "missing-chat", config)
        assertTrue(chat.result.error.orEmpty(), chat.result.ok)
        val compacted = execute(executor, "missing-compact", config, operation = AgentRuntimeWire.OP_COMPACT)
        assertFalse(compacted.result.ok)
        assertNull(compacted.result.contextSnapshot)
        assertEquals(listOf("main-chat-model"), bodies.map { it.getString("model") })
        val failed = events.filterIsInstance<AgentEvent.ContextCompaction>().single { it.phase == "failed" }
        assertEquals("COMPACTION_MODEL_UNAVAILABLE", failed.reasonCode)
    }

    @Test
    fun selectingSummaryBDoesNotMakeTargetBEnableRequestCompactionForChatA() = withServer { baseUrl, bodies ->
        val selected = selectSummaryProvider(baseUrl)
        val requested = chatConfig(baseUrl).copy(requestCompactionEnabled = true, requestCompactionInterval = 2)
        val permissions = AgentRuntimePolicy.Permissions(
            terminalTools = false, browserTools = false, autoCompaction = false,
            requestCompaction = true, requestCompactionInterval = 2,
            requestCompactionTarget = RequestCompactionTarget(selected.id, selected.models.single().modelId),
        )
        val constrained = AgentRuntimePolicy.constrain(requested, permissions)
        assertFalse(constrained.requestCompactionEnabled)
        assertEquals(requested.providerId, constrained.providerId)
        assertEquals(requested.model, constrained.model)
        assertEquals(requested.knownContextWindow, constrained.knownContextWindow)
        val result = execute(executor(permissions), "target-summary-only", constrained)
        assertTrue(result.result.error.orEmpty(), result.result.ok)
        assertEquals(listOf("main-chat-model"), bodies.map { it.getString("model") })
        assertNull(result.result.contextSnapshot)

        val matching = permissions.copy(requestCompactionTarget = RequestCompactionTarget(requested.providerId, requested.model))
        val enabled = AgentRuntimePolicy.constrain(requested, matching)
        assertTrue(enabled.requestCompactionEnabled)
        val after = execute(executor(matching), "target-chat", enabled)
        assertTrue(after.result.error.orEmpty(), after.result.ok)
        assertEquals(listOf("main-chat-model", "summary-model", "main-chat-model"), bodies.map { it.getString("model") })
        assertTrue(after.result.contextSnapshot!!.messages.any { it.contextSummary })
    }

    @Test
    fun productionSubagentResolverAlsoRoutesItsTokenTriggeredSummaryToB() =
        withServer(mainReply = "已完成的子任务真实事实。".repeat(600)) { baseUrl, bodies ->
            selectSummaryProvider(baseUrl)
            val conversation = "compaction-subagent-test"
            try {
                val executor = SubagentExecutor(
                    sessionScopeKey = conversation, parentController = AgentRunController(),
                    configProvider = { chatConfig(baseUrl).copy(contextWindow = 1000, autoCompactionEnabled = true) },
                    capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
                    scopedToolsFactory = { _, _, _ -> AgentModelClient.ToolExecutor { error("No tools expected") } },
                    skillContext = SkillContext.EMPTY, memoryContext = AgentMemoryContext.DISABLED,
                    additionalToolsProvider = { JSONArray() }, executionContext = null, onProgress = {},
                )
                val result = executor.execute(1, AgentModelClient.ToolCall(
                    id = "compaction-child", name = "subagent",
                    argumentsJson = """{"prompt":"整理此前任务","description":"压缩执行模型回归","subagent_type":"explore"}""",
                ))
                val payload = JSONObject(result.content)
                assertTrue(result.content, payload.optBoolean("ok"))
                assertEquals("Main Model", payload.getString("model"))
                assertEquals(listOf("main-chat-model", "summary-model"), bodies.map { it.getString("model") })
                assertFalse(bodies.last().has("tools"))
                assertFalse(bodies.last().toString().contains("PRIVATE_MAIN_PREFIX"))
            } finally {
                SubagentSessionStore.clearConversation(conversation)
            }
        }

    private fun executor(
        permissions: AgentRuntimePolicy.Permissions = AgentRuntimePolicy.Permissions(
            terminalTools = false, browserTools = false, deviceDirectTools = false,
            autoCompaction = false, subagentTools = false,
        ),
        events: MutableList<AgentEvent> = mutableListOf(),
    ) = AgentRuntimeRunExecutor(
        context = context, currentPermissions = { permissions }, snapshotRequest = { it },
        guiControl = GuiControlCoordinator(), onAcceptedEvent = { event, _ -> events += event },
        persistArtifacts = { _, _, _ -> },
    )

    private fun execute(
        executor: AgentRuntimeRunExecutor,
        id: String,
        config: AgentModelClient.ModelConfig,
        history: List<AgentModelClient.ConversationMessage> = history(),
        operation: String = AgentRuntimeWire.OP_CHAT,
    ): AgentRuntimeRunExecutor.Outcome {
        val runId = "compaction-executor-$id"
        runIds += runId
        val request = AgentRuntimeWire.RunRequest(
            runId = runId, prompt = if (operation == AgentRuntimeWire.OP_COMPACT) "" else "继续",
            config = config, images = emptyList(), history = history, operation = operation,
        )
        return executor.execute(AgentRuntimeSession(runId, operation = operation), request)
    }

    private fun selectSummaryProvider(baseUrl: String): OpenAiCompatibleProviderSetting {
        val provider = OpenAiCompatibleProviderSetting(
            id = "summary-provider", name = "Summary Provider", baseUrl = baseUrl, apiKey = "fixture-summary",
            models = listOf(Model(id = "summary-local-model", modelId = "summary-model", displayName = "Summary Model")),
        )
        runBlocking {
            ProviderRepository.addProvider(provider)
            SettingsDataStore.setContextCompactionSettings(ContextCompactionSettings(provider.id, provider.models.single().id))
        }
        return provider
    }

    private fun chatConfig(baseUrl: String) = AgentModelClient.ModelConfig(
        providerId = "main-provider", providerName = "Main Provider", baseUrl = baseUrl, apiKey = "fixture-chat",
        model = "main-chat-model", modelDisplayName = "Main Model", systemPrompt = "PRIVATE_MAIN_PREFIX",
        terminalTools = false, browserTools = false, deviceDirectTools = false,
        deviceSensitiveReadTools = false, deviceSensitiveActionTools = false, subagentTools = false,
        contextWindow = 128_000, autoCompactionEnabled = false, requestCompactionEnabled = false,
    )

    private fun history() = (1..2).flatMap { turn -> listOf(
        AgentModelClient.ConversationMessage("user", "历史任务 $turn"),
        AgentModelClient.ConversationMessage("assistant", "真实结果 $turn ".repeat(600)),
    ) }

    private fun withServer(
        mainReply: String = "正常主模型回答。",
        test: (String, CopyOnWriteArrayList<JSONObject>) -> Unit,
    ) {
        val bodies = CopyOnWriteArrayList<JSONObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val serverExecutor = Executors.newSingleThreadExecutor()
        server.executor = serverExecutor
        server.createContext("/") { exchange ->
            val body = JSONObject(exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) })
            bodies += body
            val text = if (body.getString("model") == "summary-model") "历史任务已完成。" else mainReply
            val choice = JSONObject().put("delta", JSONObject().put("content", text)).put("finish_reason", "stop")
            val sse = "data: ${JSONObject().put("choices", JSONArray().put(choice))}\n\n" +
                "data: ${JSONObject().put("choices", JSONArray()).put("usage", JSONObject().put("prompt_tokens", 1200).put("completion_tokens", 20))}\n\n" +
                "data: [DONE]\n\n"
            val bytes = sse.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            test("http://127.0.0.1:${server.address.port}", bodies)
        } finally {
            server.stop(0)
            serverExecutor.shutdownNow()
        }
    }
}
