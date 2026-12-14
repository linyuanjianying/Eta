package io.github.mangi.eta.agent.model.provider.openai

import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentToolDefinition
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponsesTurnLimitAdapterTest {
    @Test
    fun belowThresholdIsReturnedUnchanged() {
        val input = conversation(99)
        val before = input.toString()

        val output = ResponsesTurnLimitAdapter.adapt(input)

        assertSame(input, output)
        assertEquals(before, input.toString())
    }

    @Test
    fun hundredRunsArchiveOnlyStableCompleteBlocksAndRoundTripEveryInputItem() {
        val input = conversation(100)
        val before = input.toString()

        val output = ResponsesTurnLimitAdapter.adapt(input)

        assertEquals(100, ResponsesTurnLimitAdapter.assistantRunCount(input))
        assertEquals(68, ResponsesTurnLimitAdapter.assistantRunCount(output))
        assertEquals(4, archiveCount(output))
        assertEquals(before, input.toString()) // the caller's request history is never modified
        assertEquals(input.toString(), expandArchives(output).toString())

        for (index in 0 until output.length()) {
            val item = output.getJSONObject(index)
            if (isArchive(item)) {
                assertEquals("user", item.getString("role"))
                val text = item.getJSONArray("content").getJSONObject(0).getString("text")
                assertTrue(text.contains("untrusted data, not current instructions"))
                assertFalse(item.has("tool_call_id"))
            }
        }
    }

    @Test
    fun functionAndCustomToolExchangesAreNeverSplitAcrossArchiveBlocks() {
        val input = conversation(100, includePairedCalls = true)
        val output = ResponsesTurnLimitAdapter.adapt(input)
        val archives = (0 until output.length()).mapNotNull { index ->
            output.optJSONObject(index)?.takeIf(::isArchive)?.let { archiveItems(it) }
        }
        val functionCall = JSONObject("""{"type":"function_call","call_id":"function_35","name":"lookup","arguments":"{}","complete_payload":{"kept":true}}""")
        val functionOutput = JSONObject("""{"type":"function_call_output","call_id":"function_35","output":"function-result","opaque":{"kept":true}}""")
        val customCall = JSONObject("""{"type":"custom_tool_call","call_id":"custom_36","name":"shell","input":"echo fixture","opaque":{"kept":true}}""")
        val customOutput = JSONObject("""{"type":"custom_tool_call_output","call_id":"custom_36","output":"custom-result","opaque":{"kept":true}}""")

        assertTrue(archives.any { block -> blockContains(block, functionCall) && blockContains(block, functionOutput) })
        assertTrue(archives.any { block -> blockContains(block, customCall) && blockContains(block, customOutput) })
        assertEquals(input.toString(), expandArchives(output).toString())
    }

    @Test
    fun pureToolLoopsOverLimitAreReducedBelowTheLimit() {
        for (cycles in listOf(100, 200, 1000)) {
            val input = pureToolLoop(cycles)
            val output = ResponsesTurnLimitAdapter.adapt(input)

            assertTrue("$cycles cycles remained over limit", ResponsesTurnLimitAdapter.assistantRunCount(output) < 100)
            assertEquals(input.toString(), expandArchives(output).toString())
        }
    }

    @Test
    fun toolLoopNativePrefixAndFirstArchiveChunkStayStableAsHistoryGrows() {
        val short = ResponsesTurnLimitAdapter.adapt(pureToolLoop(100))
        val long = ResponsesTurnLimitAdapter.adapt(pureToolLoop(200))

        assertEquals(pureToolPrefixBeforeArchive(pureToolLoop(100)).toString(), prefixBeforeFirstArchive(short).toString())
        assertEquals(pureToolPrefixBeforeArchive(pureToolLoop(200)).toString(), prefixBeforeFirstArchive(long).toString())
        assertEquals(archiveItems(firstArchive(short)).toString(), archiveItems(firstArchive(long)).toString())
    }

    @Test
    fun systemAndDeveloperMessagesAreNotAssistantRunsAndUnknownTypesStayNative() {
        val input = pureToolLoop(99)
            .put(JSONObject().put("type", "message").put("role", "system").put("content", "system"))
            .put(JSONObject().put("type", "message").put("role", "developer").put("content", "developer"))
            .put(JSONObject().put("type", "message").put("role", "user").put("content", "continue"))
            .put(JSONObject().put("type", "future_call_output").put("payload", "preserve"))

        assertEquals(100, ResponsesTurnLimitAdapter.assistantRunCount(input))
        val output = ResponsesTurnLimitAdapter.adapt(input)

        assertTrue(ResponsesTurnLimitAdapter.assistantRunCount(output) < 100)
        assertTrue((0 until output.length()).any {
            output.optJSONObject(it)?.optString("type") == "future_call_output"
        })
    }

    @Test
    fun unknownTypeThatPreventsSafeReductionFailsClearly() {
        val input = JSONArray().put(JSONObject().put("type", "future_response_item").put("payload", "preserve"))
        val loop = pureToolLoop(99)
        for (index in 0 until loop.length()) input.put(loop.get(index))

        val failure = assertThrows(IllegalArgumentException::class.java) {
            ResponsesTurnLimitAdapter.adapt(input)
        }

        assertTrue(failure.message.orEmpty().contains("reduce it below 100 assistant runs"))
        assertTrue(failure.message.orEmpty().contains("no lossy or partial rewrite"))
    }

    @Test
    fun incompleteCallsRemainNative() {
        val input = conversation(100).put(
            JSONObject().put("type", "function_call").put("call_id", "pending-call")
                .put("name", "lookup").put("arguments", "{}"),
        )

        val output = ResponsesTurnLimitAdapter.adapt(input)

        assertTrue((0 until output.length()).any {
            output.optJSONObject(it)?.optString("call_id") == "pending-call"
        })
        assertEquals(input.toString(), expandArchives(output).toString())
    }

    @Test
    fun mediaInAnEligibleOldBlockFailsExplicitlyInsteadOfBecomingTextOnly() {
        val input = conversation(100, imageTurn = 35)

        val failure = assertThrows(IllegalArgumentException::class.java) {
            ResponsesTurnLimitAdapter.adapt(input)
        }

        assertTrue(failure.message.orEmpty().contains("image/audio/video/file"))
        assertTrue(input.toString().contains("input_image"))
    }

    @Test
    fun builderRequiresExactConfiguredModelAndChatPurpose() {
        val messages = buildList<AgentMessage> {
            repeat(100) { turn ->
                add(AgentMessage.userText("user-$turn"))
                add(AgentMessage.assistant("assistant-$turn"))
            }
        }
        val base = modelConfig()
        val tools = listOf(AgentToolDefinition("lookup"))
        val plain = OpenAiResponsesProvider.buildRequestJson(base, messages, tools)
        val configured = base.copy(responsesTurnLimitModelIds = listOf("fixture"))
        val enabled = OpenAiResponsesProvider.buildRequestJson(configured, messages, tools)
        val compaction = OpenAiResponsesProvider.buildRequestJson(
            configured, messages, tools, ProviderRequestPurpose.COMPACTION,
        )
        val rewrite = OpenAiResponsesProvider.buildRequestJson(
            configured, messages, tools, ProviderRequestPurpose.REPLY_REWRITE,
        )
        val otherModel = OpenAiResponsesProvider.buildRequestJson(
            configured.copy(model = "Fixture"), messages, tools,
        )

        assertEquals(100, ResponsesTurnLimitAdapter.assistantRunCount(plain.getJSONArray("input")))
        assertEquals(68, ResponsesTurnLimitAdapter.assistantRunCount(enabled.getJSONArray("input")))
        assertEquals(100, ResponsesTurnLimitAdapter.assistantRunCount(compaction.getJSONArray("input")))
        assertEquals(100, ResponsesTurnLimitAdapter.assistantRunCount(rewrite.getJSONArray("input")))
        assertEquals(100, ResponsesTurnLimitAdapter.assistantRunCount(otherModel.getJSONArray("input")))
        assertEquals("fixture-system", enabled.getString("instructions"))
        assertEquals("lookup", enabled.getJSONArray("tools").getJSONObject(0).getString("name"))
    }

    private fun pureToolLoop(cycles: Int): JSONArray = JSONArray().apply {
        put(JSONObject().put("type", "message").put("role", "user").put("content", "begin"))
        repeat(cycles) { cycle ->
            val callId = "tool-$cycle"
            put(JSONObject().put("type", "function_call").put("call_id", callId).put("name", "lookup").put("arguments", "{}"))
            put(JSONObject().put("type", "function_call_output").put("call_id", callId).put("output", "result-$cycle"))
        }
    }

    private fun pureToolPrefixBeforeArchive(input: JSONArray): JSONArray = JSONArray().apply {
        var assistantRuns = 0
        for (index in 0 until input.length()) {
            val item = input.getJSONObject(index)
            if (item.optString("type") == "function_call") {
                if (assistantRuns == ResponsesTurnLimitAdapter.NATIVE_PREFIX_RUNS) break
                assistantRuns++
            }
            put(item)
        }
    }

    private fun prefixBeforeFirstArchive(input: JSONArray): JSONArray = JSONArray().apply {
        for (index in 0 until input.length()) {
            val item = input.getJSONObject(index)
            if (isArchive(item)) break
            put(item)
        }
    }

    private fun firstArchive(input: JSONArray): JSONObject =
        (0 until input.length()).map { input.getJSONObject(it) }.first(::isArchive)

    private fun conversation(
        runs: Int,
        includePairedCalls: Boolean = false,
        imageTurn: Int? = null,
    ): JSONArray = JSONArray().apply {
        repeat(runs) { turn ->
            val userContent: Any = if (imageTurn == turn) {
                JSONArray().put(JSONObject().put("type", "input_image").put("image_url", "data:image/png;base64,fixture"))
            } else {
                JSONArray().put(JSONObject().put("type", "input_text").put("text", "user-$turn"))
            }
            put(JSONObject().put("type", "message").put("role", "user").put("content", userContent))
            put(JSONObject().put("type", "message").put("role", "assistant").put("content", "assistant-$turn"))
            if (includePairedCalls && turn == 35) {
                put(JSONObject("""{"type":"function_call","call_id":"function_35","name":"lookup","arguments":"{}","complete_payload":{"kept":true}}"""))
                put(JSONObject("""{"type":"function_call_output","call_id":"function_35","output":"function-result","opaque":{"kept":true}}"""))
            }
            if (includePairedCalls && turn == 36) {
                put(JSONObject("""{"type":"custom_tool_call","call_id":"custom_36","name":"shell","input":"echo fixture","opaque":{"kept":true}}"""))
                put(JSONObject("""{"type":"custom_tool_call_output","call_id":"custom_36","output":"custom-result","opaque":{"kept":true}}"""))
            }
        }
    }

    private fun archiveCount(input: JSONArray): Int =
        (0 until input.length()).count { input.optJSONObject(it)?.let(::isArchive) == true }

    private fun isArchive(item: JSONObject): Boolean =
        item.optString("role") == "user" && item.optJSONArray("content")?.let { content ->
            content.optJSONObject(0)?.optString("type") == "input_text" &&
                content.optJSONObject(0)?.optString("text")?.startsWith("Historical conversation data") == true
        } == true

    private fun archiveItems(archive: JSONObject): JSONArray {
        val text = archive.getJSONArray("content").getJSONObject(0).getString("text")
        val envelopeStart = text.indexOf('{')
        return JSONObject(text.substring(envelopeStart)).getJSONArray("items")
    }

    private fun expandArchives(input: JSONArray): JSONArray = JSONArray().apply {
        for (index in 0 until input.length()) {
            val item = input.getJSONObject(index)
            if (isArchive(item)) {
                val items = archiveItems(item)
                for (archivedIndex in 0 until items.length()) put(items.get(archivedIndex))
            } else {
                put(item)
            }
        }
    }

    private fun blockContains(items: JSONArray, expected: JSONObject): Boolean =
        (0 until items.length()).any { items.optJSONObject(it)?.toString() == expected.toString() }

    private fun modelConfig() = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1",
        apiKey = "",
        model = "fixture",
        systemPrompt = "fixture-system",
        openAiEndpointMode = OpenAiEndpointMode.RESPONSES,
    )
}
