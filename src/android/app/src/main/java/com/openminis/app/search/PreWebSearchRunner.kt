package com.openminis.app.search

import android.content.Context
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.LLMProvider
import com.openminis.app.ui.chat.AssistantBlock
import com.openminis.app.ui.chat.ToolBlockStatus
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

data class PreSearchOutcome(
    val result: WebSearchResult,
    val modelContextBlock: String,
    val uiBlock: AssistantBlock,
)

/**
 * Orchestrates the "Web Search Before Thinking" pipeline:
 * 1. Smart Query resolution (direct for crisp queries; 1-line LLM rewrite for follow-ups/long prompts).
 * 2. Web search + readable page snippet fetch via [PreWebSearchService].
 * 3. Grounded thinking context injection so small/quantized models (e.g. Qwen 4B, Qwen3 Coder 35B)
 *    reason over verified web facts instead of hallucinating from limited weights.
 */
object PreWebSearchRunner {

    private val followUpHints = listOf(
        "it", "this", "that", "they", "them", "those", "these", "above", "previous",
        "iska", "uska", "iske", "uske", "isme", "usme", "yeh", "ye", "vo", "woh",
    )

    suspend fun run(
        context: Context,
        userText: String,
        recentHistory: List<LLMMessage>,
        provider: LLMProvider,
        blockId: String = "presearch_${System.currentTimeMillis()}",
        startedAtMs: Long = System.currentTimeMillis(),
    ): PreSearchOutcome? {
        if (!WebSearchSettings.isEnabled(context)) return null
        val trimmed = userText.trim()
        if (trimmed.isEmpty()) return null

        val query = resolveSearchQuery(trimmed, recentHistory, provider)
        val result = PreWebSearchService.search(context, query, maxResults = 5)
        val elapsedMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L)

        val argsJson = JSONObject().apply {
            put("query", result.query)
            put("provider", result.providerUsed.id)
            put("count", result.items.size)
            val arr = JSONArray()
            for (item in result.items) {
                arr.put(JSONObject().apply {
                    put("title", item.title)
                    put("url", item.url)
                    put("snippet", item.snippet)
                })
            }
            put("results", arr)
        }.toString()

        val uiContent = buildUiSummary(result)
        val status = if (result.items.isNotEmpty()) ToolBlockStatus.SUCCESS else ToolBlockStatus.FAILED
        val title = if (result.items.isNotEmpty()) {
            "Searched ${result.items.size} sources"
        } else {
            "Web search: no results"
        }

        val uiBlock = AssistantBlock(
            id = blockId,
            kind = "tool_use",
            content = uiContent,
            toolStatus = status,
            toolTitle = title,
            toolName = "web_search",
            toolArgs = argsJson,
            durationMs = elapsedMs,
            startTimeMs = startedAtMs,
        )

        val modelContextBlock = buildModelContext(result)
        return PreSearchOutcome(
            result = result,
            modelContextBlock = modelContextBlock,
            uiBlock = uiBlock,
        )
    }

    internal suspend fun resolveSearchQuery(
        userText: String,
        recentHistory: List<LLMMessage>,
        provider: LLMProvider,
    ): String {
        val needsRewrite = shouldRewriteQuery(userText, recentHistory)
        if (!needsRewrite) {
            return userText.replace('\n', ' ').trim()
        }

        val rewritten = withTimeoutOrNull(8000L) {
            runCatching {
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
                    append("Latest user message:\n")
                    append(userText.take(600))
                }

                val resp = provider.sendMessage(
                    messages = listOf(LLMMessage(role = LLMMessage.Role.USER, content = prompt)),
                    systemPrompt = "You are a search query generator. Output ONLY 1 concise web search query (max 8 words, no quotes, no explanation) that best finds factual information to answer the user's latest message.",
                    maxTokens = 48,
                    temperature = 0.0,
                    tools = emptyList(),
                    thinkingLevel = ThinkingLevel.OFF,
                )
                resp.text
                    .lineSequence()
                    .firstOrNull { it.isNotBlank() }
                    ?.trim()
                    ?.trim('"', '\'', '`')
                    ?.take(140)
            }.getOrNull()
        }

        return rewritten?.takeIf { it.isNotBlank() }
            ?: userText.replace('\n', ' ').trim().take(160)
    }

    internal fun shouldRewriteQuery(userText: String, recentHistory: List<LLMMessage>): Boolean {
        val clean = userText.trim()
        if (clean.length > 120 || clean.contains('\n')) return true
        if (recentHistory.isEmpty()) return false
        val words = clean.lowercase().split(Regex("""\s+"""))
        return words.any { it in followUpHints }
    }

    private fun buildModelContext(result: WebSearchResult): String {
        if (result.items.isEmpty()) {
            return buildString {
                append("\n\n<web_search_attempt query=\"${result.query.replace("\"", "'")}\" status=\"no_results\"")
                if (!result.error.isNullOrBlank()) {
                    append(" error=\"${result.error.replace("\"", "'")}\"")
                }
                append(" />\n")
                append("<grounded_thinking_instructions>\n")
                append("Web search returned no results. Think carefully step-by-step and be transparent about any uncertainty rather than guessing facts.\n")
                append("</grounded_thinking_instructions>")
            }
        }

        return buildString {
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
            append("Before answering, think step-by-step using the <web_search_results> above:\n")
            append("1. Verify key facts, dates, APIs, or numbers directly against the retrieved sources.\n")
            append("2. Cross-check conflicting information across sources and prefer primary/authoritative sources.\n")
            append("3. Synthesize a clear, high-quality, accurate answer. Cite relevant sources inline (e.g. [1], [2]) or with links.\n")
            append("4. If the retrieved results are incomplete, clearly state what is verified and what remains uncertain—never fabricate details.\n")
            append("</grounded_thinking_instructions>")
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
