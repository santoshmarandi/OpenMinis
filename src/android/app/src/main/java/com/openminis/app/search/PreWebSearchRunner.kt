package com.openminis.app.search

import android.content.Context
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.LLMProvider
import com.openminis.app.ui.chat.AssistantBlock
import com.openminis.app.ui.chat.ToolBlockStatus
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

data class PreSearchOutcome(
    val result: WebSearchResult,
    val modelContextBlock: String,
    val uiBlocks: List<AssistantBlock>,
)

/**
 * Orchestrates the 3-stage "Think -> Web Search -> Think & Answer" pipeline:
 * 1. Stage 1 (Initial Thinking): The model reasons about the user's question and
 *    plans 1-2 crisp web search queries (`SEARCH_QUERY: ...`).
 * 2. Stage 2 (Web Search): Searches the web via [PreWebSearchService] and fetches
 *    top readable page excerpts.
 * 3. Stage 3 (Grounded Thinking & Answer): Injects initial thoughts + retrieved web
 *    results + grounded thinking instructions into the main agent loop so even small
 *    or quantized models think over verified facts before answering.
 */
object PreWebSearchRunner {

    private const val STAGE1_TIMEOUT_MS = 25_000L

    suspend fun run(
        context: Context,
        userText: String,
        recentHistory: List<LLMMessage>,
        provider: LLMProvider,
        thinkingLevel: ThinkingLevel = ThinkingLevel.MEDIUM,
        preThinkBlockId: String = "prethink_${System.currentTimeMillis()}",
        searchBlockId: String = "presearch_${System.currentTimeMillis()}",
        startedAtMs: Long = System.currentTimeMillis(),
        onPreThinkUpdate: suspend (String) -> Unit = {},
        onSearchStart: suspend (String) -> Unit = {},
    ): PreSearchOutcome? {
        if (!WebSearchSettings.isEnabled(context)) return null
        val trimmed = userText.trim()
        if (trimmed.isEmpty()) return null

        // Stage 1: Initial Thinking & Search Planning
        val stage1 = thinkBeforeSearch(
            userText = trimmed,
            recentHistory = recentHistory,
            provider = provider,
            thinkingLevel = thinkingLevel,
            onThinkDelta = onPreThinkUpdate,
        )

        val queries = stage1.queries.ifEmpty {
            listOf(trimmed.replace('\n', ' ').trim().take(160))
        }
        val primaryQuery = queries.first()
        onSearchStart(primaryQuery)

        // Stage 2: Web Search (run up to 2 planned queries, deduplicate by URL)
        val searchStartedAt = System.currentTimeMillis()
        val combinedItems = mutableListOf<WebSearchItem>()
        val seenUrls = mutableSetOf<String>()
        var usedProvider = WebSearchProvider.DUCKDUCKGO
        var lastError: String? = null

        for (q in queries.take(2)) {
            val res = PreWebSearchService.search(context, q, maxResults = 4)
            usedProvider = res.providerUsed
            if (res.error != null) lastError = res.error
            for (item in res.items) {
                if (seenUrls.add(item.url) && combinedItems.size < 6) {
                    combinedItems.add(item)
                }
            }
        }

        val combinedResult = WebSearchResult(
            query = queries.joinToString(" | "),
            providerUsed = usedProvider,
            items = combinedItems,
            error = if (combinedItems.isEmpty()) lastError else null,
        )
        val searchElapsedMs = (System.currentTimeMillis() - searchStartedAt).coerceAtLeast(1L)

        val argsJson = JSONObject().apply {
            put("query", combinedResult.query)
            put("provider", combinedResult.providerUsed.id)
            put("count", combinedResult.items.size)
            val arr = JSONArray()
            for (item in combinedResult.items) {
                arr.put(JSONObject().apply {
                    put("title", item.title)
                    put("url", item.url)
                    put("snippet", item.snippet)
                })
            }
            put("results", arr)
        }.toString()

        val searchBlock = AssistantBlock(
            id = searchBlockId,
            kind = "tool_use",
            content = buildUiSummary(combinedResult),
            toolStatus = if (combinedResult.items.isNotEmpty()) ToolBlockStatus.SUCCESS else ToolBlockStatus.FAILED,
            toolTitle = if (combinedResult.items.isNotEmpty()) {
                "Searched ${combinedResult.items.size} sources"
            } else {
                "Web search: no results"
            },
            toolName = "web_search",
            toolArgs = argsJson,
            durationMs = searchElapsedMs,
            startTimeMs = searchStartedAt,
        )

        val uiBlocks = buildList {
            if (stage1.thoughts.isNotBlank()) {
                add(
                    AssistantBlock(
                        id = preThinkBlockId,
                        kind = "thinking",
                        content = stage1.thoughts,
                        durationMs = (searchStartedAt - startedAtMs).coerceAtLeast(1L),
                        startTimeMs = startedAtMs,
                    ),
                )
            }
            add(searchBlock)
        }

        // Stage 3 context: initial thoughts + web search results + grounded thinking instructions
        val modelContextBlock = buildModelContext(combinedResult, stage1.thoughts)
        return PreSearchOutcome(
            result = combinedResult,
            modelContextBlock = modelContextBlock,
            uiBlocks = uiBlocks,
        )
    }

    internal data class Stage1Plan(
        val thoughts: String,
        val queries: List<String>,
    )

    private suspend fun thinkBeforeSearch(
        userText: String,
        recentHistory: List<LLMMessage>,
        provider: LLMProvider,
        thinkingLevel: ThinkingLevel,
        onThinkDelta: suspend (String) -> Unit,
    ): Stage1Plan {
        val thinkSb = StringBuilder()
        val textSb = StringBuilder()

        val contextTurns = recentHistory.takeLast(4).mapNotNull { msg ->
            val roleLabel = when (msg.role) {
                LLMMessage.Role.USER -> "User"
                LLMMessage.Role.ASSISTANT -> "Assistant"
                else -> null
            } ?: return@mapNotNull null
            val text = msg.content.trim().take(240)
            if (text.isEmpty()) null else "$roleLabel: $text"
        }.joinToString("\n")

        val prompt = buildString {
            if (contextTurns.isNotEmpty()) {
                append("Recent conversation:\n")
                append(contextTurns)
                append("\n\n")
            }
            append("Latest user request:\n")
            append(userText.take(1000))
        }

        val effectiveLevel = if (thinkingLevel.isEnabled) thinkingLevel else ThinkingLevel.MEDIUM
        val systemPrompt =
            "You are in Stage 1 (Initial Thinking & Web Search Planning). " +
                "First, think step-by-step about what the user is asking, what facts or recent details could be missing or uncertain in your own weights, and what needs to be verified on the web. " +
                "Then, at the end of your output, write 1 or 2 concise web search queries, each on its own line starting strictly with `SEARCH_QUERY: `. " +
                "Do NOT write the final answer yet."

        withTimeoutOrNull(STAGE1_TIMEOUT_MS) {
            runCatching {
                var lastEmitLen = 0
                provider.streamMessage(
                    messages = listOf(LLMMessage(role = LLMMessage.Role.USER, content = prompt)),
                    systemPrompt = systemPrompt,
                    maxTokens = 512,
                    temperature = 0.2,
                    tools = emptyList(),
                    thinkingLevel = effectiveLevel,
                ).catch {
                    // Swallow stream error and fall back gracefully to direct query
                }.collect { chunk ->
                    when (chunk) {
                        is LLMStreamChunk.ThinkingDelta -> {
                            thinkSb.append(chunk.text)
                            if (thinkSb.length - lastEmitLen >= 24) {
                                lastEmitLen = thinkSb.length
                                onThinkDelta(thinkSb.toString())
                            }
                        }
                        is LLMStreamChunk.ReasoningContent -> {
                            if (chunk.content.length > thinkSb.length) {
                                thinkSb.clear()
                                thinkSb.append(chunk.content)
                                onThinkDelta(thinkSb.toString())
                            }
                        }
                        is LLMStreamChunk.Text -> {
                            textSb.append(chunk.text)
                            if (thinkSb.isEmpty()) {
                                val preview = extractInitialThoughts("", textSb.toString())
                                if (preview.length - lastEmitLen >= 32) {
                                    lastEmitLen = preview.length
                                    onThinkDelta(preview)
                                }
                            }
                        }
                        else -> {}
                    }
                }
            }
        }

        val rawText = textSb.toString()
        val thoughts = extractInitialThoughts(thinkSb.toString(), rawText)
        if (thoughts.isNotBlank()) {
            onThinkDelta(thoughts)
        }
        val queries = extractPlannedQueries(rawText)
        return Stage1Plan(thoughts = thoughts, queries = queries)
    }

    internal fun extractPlannedQueries(rawText: String): List<String> {
        if (rawText.isBlank()) return emptyList()
        val regex = Regex("""(?im)^SEARCH_QUERY:\s*(.+)$""")
        return regex.findAll(rawText)
            .map { it.groupValues[1].trim().trim('"', '\'', '`').take(140) }
            .filter { it.isNotBlank() }
            .distinct()
            .take(2)
            .toList()
    }

    internal fun extractInitialThoughts(thinkingStream: String, rawText: String): String {
        val native = thinkingStream.trim()
        val withoutSearchLines = rawText
            .lineSequence()
            .filterNot { it.trimStart().startsWith("SEARCH_QUERY:", ignoreCase = true) }
            .joinToString("\n")
            .replace(Regex("""</?think>""", RegexOption.IGNORE_CASE), "")
            .trim()
        return when {
            native.isNotBlank() && withoutSearchLines.isNotBlank() -> "$native\n\n$withoutSearchLines"
            native.isNotBlank() -> native
            else -> withoutSearchLines
        }.take(1600)
    }

    private fun buildModelContext(result: WebSearchResult, initialThoughts: String): String {
        return buildString {
            if (initialThoughts.isNotBlank()) {
                append("\n\n<stage1_initial_thinking>\n")
                append(initialThoughts)
                append("\n</stage1_initial_thinking>")
            }
            if (result.items.isEmpty()) {
                append("\n\n<web_search_attempt query=\"${result.query.replace("\"", "'")}\" status=\"no_results\"")
                if (!result.error.isNullOrBlank()) {
                    append(" error=\"${result.error.replace("\"", "'")}\"")
                }
                append(" />\n")
                append("<grounded_thinking_instructions>\n")
                append("Web search returned no results. Re-think carefully step-by-step and be transparent about any uncertainty rather than guessing facts.\n")
                append("</grounded_thinking_instructions>")
            } else {
                append("\n\n<web_search_results query=\"${result.query.replace("\"", "'")}\" provider=\"${result.providerUsed.id}\">\n")
                result.items.forEachIndexed { index, item ->
                    val n = index + 1
                    append("[$n] ${item.title}\n")
                    append("URL: ${item.url}\n")
                    if (item.snippet.isNotBlank()) {
                        append("Snippet: ${item.snippet}\n")
                    }
                    if (item.pageExcerpt.isNotBlank()) {
                        append("Excerpt: ${item.pageExcerpt}\n")
                    }
                    append("\n")
                }
                append("</web_search_results>\n")
                append("<grounded_thinking_instructions>\n")
                append("Stage 3 (Grounded Thinking & Final Answer): Review your <stage1_initial_thinking> alongside the <web_search_results> above. Think step-by-step:\n")
                append("1. Verify key facts, dates, APIs, or numbers directly against the retrieved sources.\n")
                append("2. Correct any assumptions from Stage 1 that conflict with the retrieved evidence.\n")
                append("3. Synthesize an intelligent, accurate, high-quality answer. Cite relevant sources inline (e.g. [1], [2]) or with links.\n")
                append("4. If the retrieved results are incomplete, clearly state what is verified and what remains uncertain—never fabricate details.\n")
                append("</grounded_thinking_instructions>")
            }
        }
    }

    private fun buildUiSummary(result: WebSearchResult): String {
        if (result.items.isEmpty()) {
            return "Query: ${result.query}\n" + (result.error ?: "No results found.")
        }
        return buildString {
            append("Query: ${result.query}\n\n")
            result.items.forEachIndexed { idx, item ->
                append("${idx + 1}. ${item.title}\n${item.url}\n")
                if (item.snippet.isNotBlank()) append("${item.snippet}\n")
                append("\n")
            }
        }.trim()
    }
}
