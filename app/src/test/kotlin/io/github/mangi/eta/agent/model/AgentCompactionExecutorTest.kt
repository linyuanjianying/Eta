package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelExecutionException
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AssistantBlockKind
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ProviderTypes
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class AgentCompactionExecutorTest {
    private val chatConfig = AgentModelClient.ModelConfig(
        providerId = "chat-provider", providerName = "Chat Provider",
        baseUrl = "https://chat.invalid", apiKey = "CHAT_CREDENTIAL",
        model = "chat-model", modelDisplayName = "Chat Model", systemPrompt = "PRIVATE_MAIN_PREFIX",
        contextWindow = 10_000, autoCompactionEnabled = false,
        browserTools = false, deviceDirectTools = false,
    )
    private val summaryConfig = chatConfig.copy(
        providerId = "summary-provider", providerName = "Summary Provider",
        baseUrl = "https://summary.invalid", apiKey = "SUMMARY_CREDENTIAL",
        model = "summary-model", modelDisplayName = "Summary Model", systemPrompt = "PRIVATE_SUMMARY_SETTING",
        openAiEndpointMode = OpenAiEndpointMode.RESPONSES,
        hostedWebSearchEnabled = true,
        // These settings belong to the summary executor, not the main run's trigger policy.
        contextWindow = 1, autoCompactionEnabled = true,
    )
    private val noTools = AgentModelClient.ToolExecutor { error("Unexpected tool execution") }

    @Test
    fun manualSummaryUsesBWhileChatBeforeAndAfterStillUsesA() {
        val calls = mutableListOf<String>()
        var resolutions = 0
        val main = provider { request, _ ->
            calls += "A:${request.purpose}"
            assertSame(chatConfig, request.config)
            assertEquals("main-session", request.sessionId)
            response("主模型回答。")
        }
        val summary = provider { request, _ ->
            calls += "B:${request.purpose}"
            assertIsolated(request)
            response("已完成此前任务，保留真实结果。")
        }
        val resolver = {
            resolutions++
            AgentCompactionExecutor(summaryConfig, summary)
        }
        AgentModelClient.complete(
            chatConfig, "压缩前", noTools, history = history(), provider = main,
            sessionId = "main-session", compactionExecutor = resolver,
        )
        assertEquals(0, resolutions)
        val compacted = AgentModelClient.complete(
            chatConfig, "", noTools, history = history(), provider = main, compactOnly = true,
            sessionId = "main-session", compactionExecutor = resolver,
        )
        AgentModelClient.complete(
            chatConfig, "压缩后", noTools, history = compacted.contextSnapshot!!.messages, provider = main,
            sessionId = "main-session", compactionExecutor = resolver,
        )

        assertEquals(listOf("A:CHAT", "B:COMPACTION", "A:CHAT"), calls)
        assertEquals(1, resolutions)
        assertEquals("", compacted.content)
        assertTrue(compacted.transcript.isEmpty())
        val encoded = compacted.contextSnapshot!!.encode()
        assertFalse(encoded.contains("SUMMARY_CREDENTIAL"))
        assertFalse(encoded.contains("summary-provider"))
        assertFalse(encoded.contains("summary-model"))
    }

    @Test
    fun tokenTriggerUsesBWithoutReplacingAModelWindowOrUsage() {
        val config = chatConfig.copy(
            autoCompactionEnabled = true,
        )
        val calls = mutableListOf<String>()
        val events = mutableListOf<AgentEvent>()
        var chatRounds = 0
        var resolutions = 0
        val firstInput = 8500
        val main = provider { request, emit ->
            calls += "A:${request.purpose}"
            assertSame(config, request.config)
            assertEquals(10_000, request.config.knownContextWindow)
            assertEquals("main-session", request.sessionId)
            assertTrue(request.messages.toString().contains("PRIVATE_MAIN_PREFIX"))
            assertTrue(request.messages.toString().contains("当前请求"))
            if (++chatRounds == 1) {
                emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = firstInput, outputTokens = 7)))
                toolResponse()
            } else {
                assertTrue(request.messages.toString().contains("已归档历史与工具结果"))
                emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 1000, outputTokens = 11)))
                response("全部完成。")
            }
        }
        val summary = provider { request, emit ->
            calls += "B:${request.purpose}"
            assertIsolated(request)
            emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 900_000, outputTokens = 23)))
            response("已归档历史与工具结果。")
        }
        val result = AgentModelClient.complete(
            config, "当前请求", AgentModelClient.ToolExecutor { AgentModelClient.ToolResult("实际工具结果") },
            history = history(), provider = main, sessionId = "main-session",
            compactionExecutor = {
                resolutions++
                AgentCompactionExecutor(summaryConfig, summary)
            },
            onEvent = events::add,
        )

        assertEquals(listOf("A:CHAT", "B:COMPACTION", "A:CHAT"), calls)
        assertEquals(1, resolutions)
        assertEquals("全部完成。", result.content)
        assertTrue(result.transcript.none { it.contextSummary })
        val chatUsage = events.filterIsInstance<AgentEvent.UsageReceived>().last().usage
        assertEquals(firstInput + 1000, chatUsage.inputTokens)
        assertEquals(18, chatUsage.outputTokens)
        assertEquals(2, chatUsage.stepCount)
        assertEquals(AgentTokenUsage.REQUEST_KIND_CHAT, chatUsage.requestKind)
        val summaryUsage = events.filterIsInstance<AgentEvent.ContextCompaction>()
            .single { it.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED }.usage!!
        assertEquals(900_000, summaryUsage.inputTokens)
        assertEquals(23, summaryUsage.outputTokens)
        assertEquals(1, summaryUsage.stepCount)
        assertEquals(AgentTokenUsage.REQUEST_KIND_COMPACTION, summaryUsage.requestKind)
    }

    @Test
    fun nullSelectionUsesActualRunConfigAndProviderAndKeepsCacheReuse() {
        for (hasResolver in listOf(false, true)) {
            var resolutions = 0
            var summaries = 0
            val actual = provider { request, _ ->
                summaries++
                assertSame(chatConfig, request.config)
                assertEquals("main-session", request.sessionId)
                assertEquals(ProviderRequestPurpose.COMPACTION, request.purpose)
                assertTrue(request.messages.toString().contains("PRIVATE_MAIN_PREFIX"))
                assertTrue(request.tools.size > 0)
                response("此前工作已完成。")
            }
            val resolver: (() -> AgentCompactionExecutor?)? = if (hasResolver) ({ resolutions++; null }) else null
            val result = AgentModelClient.complete(
                chatConfig, "", noTools, history = history(), provider = actual, compactOnly = true,
                sessionId = "main-session", compactionExecutor = resolver,
            )
            assertEquals(1, summaries)
            assertEquals(if (hasResolver) 1 else 0, resolutions)
            assertNotNull(result.contextSnapshot)
        }
    }

    @Test
    fun explicitSameModelStillIsolatesItsPrefixToolsAndSession() {
        val summarySessions = mutableListOf<String>()
        val sameProvider = provider { request, _ ->
            summarySessions += request.sessionId
            assertEquals(chatConfig.providerId, request.config.providerId)
            assertEquals(chatConfig.model, request.config.model)
            assertEquals(ProviderRequestPurpose.COMPACTION, request.purpose)
            assertEquals(0, request.tools.size)
            assertNotEquals("main-session", request.sessionId)
            assertFalse(request.messages.toString().contains("PRIVATE_MAIN_PREFIX"))
            response("已完成此前任务。")
        }
        repeat(2) {
            AgentModelClient.complete(
                chatConfig, "", noTools, history = history(), provider = sameProvider, compactOnly = true,
                sessionId = "main-session", compactionExecutor = { AgentCompactionExecutor(chatConfig, sameProvider) },
            )
        }
        assertEquals(2, summarySessions.distinct().size)
    }

    @Test
    fun unavailableSelectionResolvesOnlyWhenCompactionActuallyRuns() {
        val missing = AgentModelFailure("CONTEXT_COMPACTION_MODEL_UNAVAILABLE", false, "Invalid selected model")
        var resolutions = 0
        var chats = 0
        val main = provider { request, _ ->
            chats++
            assertEquals(ProviderRequestPurpose.CHAT, request.purpose)
            response("正常回答。")
        }
        val resolver: () -> AgentCompactionExecutor? = { resolutions++; throw missing }
        val original = history()
        val normal = AgentModelClient.complete(
            chatConfig, "不需摘要", noTools, history = original, provider = main, compactionExecutor = resolver,
        )
        assertEquals("正常回答。", normal.content)
        assertEquals(0, resolutions)
        val failure = assertThrows(AgentModelExecutionException::class.java) {
            AgentModelClient.complete(
                chatConfig, "", noTools, history = original, provider = main, compactOnly = true,
                compactionExecutor = resolver,
            )
        }
        assertSame(missing, failure.cause)
        assertNull(failure.contextSnapshot)
        assertEquals(1, chats)
        assertEquals(1, resolutions)
        assertEquals(history(), original)
    }

    @Test
    fun chatOverflowFailsDirectlyWithoutResolvingSummaryOrReplayingChat() {
        var chats = 0
        val failure = assertThrows(AgentModelExecutionException::class.java) {
            AgentModelClient.complete(
                chatConfig.copy(autoCompactionEnabled = true), "继续", noTools, history = history(),
                provider = provider { request, _ ->
                    chats++
                    assertEquals(ProviderRequestPurpose.CHAT, request.purpose)
                    throw AgentModelFailure("CONTEXT_OVERFLOW", false, "Too long")
                },
                compactionExecutor = { error("Overflow must not resolve or run a summary executor") },
            )
        }
        assertEquals(1, chats)
        assertEquals("CONTEXT_OVERFLOW", (failure.cause as AgentModelFailure).code)
        assertTrue(failure.transcript.isEmpty())
        assertNull(failure.contextSnapshot)
    }

    @Test
    fun selectedConfigValidationIsReusableLazyAndDoesNotStartANestedLoop() {
        val invalidConfigs = listOf(
            summaryConfig.copy(baseUrl = ""), summaryConfig.copy(apiKey = ""),
            summaryConfig.copy(model = ""), summaryConfig.copy(extraBodyJson = "not-json"),
        )
        invalidConfigs.forEach { invalid ->
            var resolutions = 0
            val main = provider { _, _ -> response("正常回答。") }
            val selected = provider { _, _ -> error("Invalid config must never reach the provider") }
            val resolver = { resolutions++; AgentCompactionExecutor(invalid, selected) }
            AgentModelClient.complete(chatConfig, "普通对话", noTools, provider = main, compactionExecutor = resolver)
            assertEquals(0, resolutions)
            val original = messages()
            val before = original.toString()
            assertThrows(Exception::class.java) {
                AgentContextCompactor(chatConfig, main, AgentRunController(), compactionExecutor = resolver)
                    .compactWithOutcome(original, 1)
            }
            assertEquals(1, resolutions)
            assertEquals(before, original.toString())
        }
        AgentModelClient.validateConfig(summaryConfig)
    }

    @Test
    fun resolverFailuresRetainTheExistingStrictAndFinalFailureMatrix() {
        for (trigger in listOf("manual", "token")) for (final in listOf(false, true)) {
            val original = messages()
            val before = original.toString()
            val events = mutableListOf<AgentEvent>()
            var resolutions = 0
            val failure = AgentModelFailure("CONTEXT_COMPACTION_MODEL_UNAVAILABLE", false, "Missing selected model")
            val session = AgentContextSession(
                config = chatConfig.copy(autoCompactionEnabled = trigger == "token"),
                messages = original, systemCount = 1, operationId = "operation",
                provider = provider { _, _ -> error("Must not fall back to CHAT") },
                runController = AgentRunController(),
                onEvent = events::add, onContextSnapshot = { fail("Failed summary must not be committed") },
                compactionExecutor = { resolutions++; throw failure },
            )
            if (trigger == "token") session.observeInputTokens(8500)
            if (!final) {
                assertSame(failure, assertThrows(AgentModelFailure::class.java) {
                    session.compact(force = trigger == "manual", final = final)
                })
            } else {
                session.compact(force = trigger == "manual", final = final)
            }
            assertEquals(before, original.toString())
            assertEquals(1, resolutions)
            assertEquals(listOf("started", "failed"), events.filterIsInstance<AgentEvent.ContextCompaction>().map { it.phase })
            if (final) assertEquals(AgentConversationCodec.transcript(original, 1), session.snapshot()!!.messages)
            else assertNull(session.snapshot())
        }
    }

    @Test
    fun customRequestErrorsAndCheckpointFailureNeverReplaceOrReplayHistory() {
        for (failureKind in listOf("http400", "overflow", "truncated", "tool-call", "checkpoint")) {
            val original = messages()
            val before = original.toString()
            val events = mutableListOf<AgentEvent>()
            var requests = 0
            val selected = provider { request, emit ->
                requests++
                assertIsolated(request)
                when (failureKind) {
                    "http400" -> throw AgentModelFailure("HTTP_400", false, "Rejected")
                    "overflow" -> throw AgentModelFailure("CONTEXT_OVERFLOW", false, "Too long")
                    "truncated" -> response("半截摘要", "length")
                    "tool-call" -> {
                        emit(ProviderEvent.BlockStart(AssistantBlockKind.TOOL_CALL, 0, "bad-call", "get_current_context"))
                        response("")
                    }
                    else -> response("不得提交的候选摘要。")
                }
            }
            val session = AgentContextSession(
                chatConfig, original, 1, "operation", provider { _, _ -> error("Must not use CHAT provider") },
                AgentRunController(), events::add,
                { if (failureKind == "checkpoint") throw IOException("Checkpoint failed") else fail("Unexpected commit") },
                mainSessionId = "main-session", enableCacheReuse = true,
                compactionExecutor = { AgentCompactionExecutor(summaryConfig, selected) },
            )
            assertThrows(Exception::class.java) { session.compact(force = true) }
            assertEquals("Isolated custom requests must not use cached-path fallback or overflow replay", 1, requests)
            assertEquals(before, original.toString())
            assertNull(session.snapshot())
            assertTrue(events.filterIsInstance<AgentEvent.ContextCompaction>().none { it.phase == "completed" })
        }
    }

    @Test
    fun customAndResolverCancellationPropagateEvenForFinalManualCompaction() {
        for (failureKind in listOf("controller", "cancellation", "interrupted", "resolver")) {
            for (final in listOf(false, true)) {
                val original = messages()
                val before = original.toString()
                val controller = AgentRunController()
                val selected = provider { _, _ ->
                    when (failureKind) {
                        "controller" -> { controller.cancel(); response("不得提交") }
                        "cancellation" -> throw CancellationException("Cancelled summary")
                        "interrupted" -> throw InterruptedException("Interrupted summary")
                        else -> error("Cancelled resolver must not reach provider")
                    }
                }
                val session = AgentContextSession(
                    chatConfig,
                    original, 1, "operation", provider { _, _ -> error("Must not fall back") },
                    controller, {}, { fail("Cancellation must not commit") },
                    compactionExecutor = {
                        if (failureKind == "resolver") throw CancellationException("Cancelled resolver")
                        AgentCompactionExecutor(summaryConfig, selected)
                    },
                )
                try {
                    val expected = when (failureKind) {
                        "controller" -> AgentRunCancelledException::class.java
                        "interrupted" -> InterruptedException::class.java
                        else -> CancellationException::class.java
                    }
                    assertThrows(expected) { session.compact(force = true, final = final) }
                    assertEquals(before, original.toString())
                    assertNull(session.snapshot())
                    if (failureKind == "interrupted") assertTrue(Thread.currentThread().isInterrupted)
                } finally {
                    Thread.interrupted()
                }
            }
        }
    }

    @Test
    fun isolatedSummaryKeepsRecentTurnLocalByDefault() {
        val original = messages()
        val recent = listOf(AgentMessage.userText("RECENT_QUESTION"), response("RECENT_REPLY").assistantMessage)
        original.addAll(recent)
        val selected = provider { request, _ ->
            assertIsolated(request)
            val text = request.messages.toString()
            assertTrue(text.contains("此前任务"))
            assertFalse(text.contains("RECENT_QUESTION"))
            assertFalse(text.contains("RECENT_REPLY"))
            response("已整理此前任务。")
        }
        val outcome = AgentContextCompactor(
            chatConfig, provider { _, _ -> error("Must not use main provider") }, AgentRunController(),
            compactionExecutor = { AgentCompactionExecutor(summaryConfig, selected) },
        ).compactWithOutcome(original, 1)
        assertEquals(recent, outcome.messages.takeLast(2))
    }

    @Test
    fun isolatedSummaryRedactsScreensSensitiveToolsAndAllProtocolOpaqueState() {
        val original = messages()
        original.add(AgentMessage.user("用户历史图片", listOf(
            AgentModelClient.ModelImage("data:image/png;base64,PRIVATE_IMAGE", "image/png", 10),
        ), screenContext = "PRIVATE_SCREEN_CONTEXT"))
        original.add(AgentMessage.assistant(
            reasoningContent = "PRIVATE_THINKING",
            toolCalls = listOf(AgentModelClient.ToolCall("call-1", "get_current_context", "PRIVATE_ARGUMENTS")),
            replayState = ProviderReplayState.OpenAiResponses(listOf("PRIVATE_RESPONSES")),
        ))
        original.add(AgentMessage.ToolResult("call-1", "PRIVATE_RESULT"))
        original.add(response("读取完成。/workspace/result.txt ID=42").assistantMessage)
        original.add(AgentMessage.userText("最新请求原样保留"))
        val crossProtocolConfig = summaryConfig.copy(providerType = ProviderTypes.ANTHROPIC)
        val selected = provider(endpoint = EndpointKind.ANTHROPIC_MESSAGES) { request, _ ->
            assertIsolated(request)
            assertEquals(ProviderTypes.ANTHROPIC, request.config.providerType)
            val text = request.messages.toString()
            listOf("PRIVATE_IMAGE", "PRIVATE_SCREEN_CONTEXT", "PRIVATE_THINKING", "PRIVATE_ARGUMENTS", "PRIVATE_RESULT",
                "PRIVATE_RESPONSES", "PRIVATE_ANTHROPIC", "PRIVATE_GEMINI", "PRIVATE_VERTEX").forEach {
                assertFalse("Summary leaked $it", text.contains(it))
            }
            assertTrue(text.contains("/workspace/result.txt"))
            assertTrue(text.contains("ID=42"))
            response("已读取结果文件，原始敏感数据不保留。")
        }
        val outcome = AgentContextCompactor(
            chatConfig, provider { _, _ -> error("Must not use main provider") }, AgentRunController(),
            mainTools = listOf(AgentToolDefinition("private-main-tool")), mainSessionId = "main-session",
            messageProjector = { error("An isolated executor must not project the main prefix") }, enableCacheReuse = true,
            compactionExecutor = { AgentCompactionExecutor(crossProtocolConfig, selected) },
        // Fold the sensitive tool exchange so the retained tail cannot bypass the redaction checks.
        ).compactWithOutcome(original, 1, retainRecentTail = false)

        assertEquals(summaryConfig.providerId, outcome.providerId)
        assertEquals(summaryConfig.providerName, outcome.providerName)
        assertEquals(summaryConfig.model, outcome.model)
        assertEquals(summaryConfig.modelDisplayName, outcome.modelDisplayName)
        assertEquals("最新请求原样保留", (outcome.messages.last() as AgentMessage.User).plainText())
    }

    @Test
    fun followedExecutorOutcomeIdentityUsesCurrentRunRatherThanFactoryProtocolId() {
        val outcome = AgentContextCompactor(
            chatConfig, provider { _, _ -> response("已完成历史操作。") }, AgentRunController(),
            compactionExecutor = { null },
        ).compactWithOutcome(messages(), 1)
        assertEquals(chatConfig.providerId, outcome.providerId)
        assertEquals(chatConfig.providerName, outcome.providerName)
        assertEquals(chatConfig.model, outcome.model)
        assertEquals(chatConfig.modelDisplayName, outcome.modelDisplayName)
    }

    private fun assertIsolated(request: ProviderRequest) {
        assertEquals(ProviderRequestPurpose.COMPACTION, request.purpose)
        assertEquals(summaryConfig.providerId, request.config.providerId)
        assertEquals(summaryConfig.model, request.config.model)
        assertEquals(0, request.tools.size)
        assertTrue(request.toolResultImages.isEmpty())
        assertNotEquals("main-session", request.sessionId)
        assertFalse(request.config.hostedWebSearchEnabled)
        assertFalse(request.effectiveConfig.usesHostedWebSearch)
        assertEquals(2, request.messages.size)
        assertEquals("system", AgentConversationCodec.toConversationMessage(request.messages[0]).role)
        assertEquals("user", AgentConversationCodec.toConversationMessage(request.messages[1]).role)
        assertFalse(request.messages.toString().contains("PRIVATE_MAIN_PREFIX"))
        assertFalse(request.messages.toString().contains("PRIVATE_SUMMARY_SETTING"))
    }

    private fun history() = (1..2).flatMap { turn -> listOf(
        AgentModelClient.ConversationMessage("user", "此前任务 $turn"),
        AgentModelClient.ConversationMessage("assistant", "已确认事实 $turn ".repeat(500)),
    ) }

    private fun messages() = mutableListOf<AgentMessage>(AgentMessage.system("PRIVATE_MAIN_PREFIX")).apply {
        history().mapNotNullTo(this, AgentConversationCodec::toAgentMessage)
    }

    private fun response(text: String, stop: String = "stop") = ProviderResponse(AgentMessage.assistant(
        text, stopReason = io.github.mangi.eta.agent.model.provider.AssistantStopReason.fromWireValue(stop), rawStopReason = stop,
    ))

    private fun toolResponse() = ProviderResponse(AgentMessage.assistant(
        toolCalls = listOf(AgentModelClient.ToolCall("call-1", "get_current_context", "{}")),
    ))

    private fun provider(
        endpoint: EndpointKind = EndpointKind.CHAT_COMPLETIONS,
        block: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse,
    ): AgentProviderClient = object : AgentProviderClient {
        override val id = "fixture-protocol"
        override val capabilities = ProviderCapabilities(endpoint)
        override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit) =
            block(request, onEvent)
    }
}
