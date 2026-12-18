package com.openminis.app.search

import android.content.Context
import com.openminis.app.browser.BrowserTabPool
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
 * Orchestrates the self-verifying pipeline:
 * 1. Initial Thinking & Search Planning (`thinkBeforeSearch`)
 * 2. Web Search using Minis' inbuilt browser (`BrowserTabPool`)
 * 3. Thinking & Verification (`verifyRetrievedEvidence`) — checks if the retrieved
 *    information accurately & completely answers the user's request. If not,
 *    repeats the think -> browser search -> verify loop (up to [MAX_ROUNDS]) with
 *    refined queries until verified.
 * 4. Injects verified evidence + thinking summary into the main agent loop for
 *    the final high-quality answer.
 */
object PreWebSearchRunner {

    private const val STAGE1_TIMEOUT_MS = 25_000L
    private const val VERIFY_TIMEOUT_MS = 25_000L
    private const val MAX_ROUNDS = 2

    suspend fun run(
        context: Context,
        userText: String,
        recentHistory: List<LLMMessage>,
        provider: LLMProvider,
        thinkingLevel: ThinkingLevel = ThinkingLevel.MEDIUM,
        browserTabPool: BrowserTabPool? = null,
        browserOwnerId: String = "presearch",
        preThinkBlockId: String = "prethink_${System.currentTimeMillis()}",
        searchBlockId: String = "presearch_${System.currentTimeMillis()}",
        startedAtMs: Long = System.currentTimeMillis(),
        onPreThinkUpdate: suspend (String) -> Unit = {},
        onSearchStart: suspend (String) -> Unit = {},
    ): PreSearchOutcome? {
        if (!WebSearchSettings.isEnabled(context)) return null
        val trimmed = userText.trim()
        if (trimmed.isEmpty()) return null

        val accumulatedThoughts = StringBuilder()
        val combinedItems = mutableListOf<WebSearchItem>()
        val seenUrls = mutableSetOf<String>()
        val allQueries = mutableListOf<String>()
        var usedProvider = WebSearchSettings.getProvider(context)
        var lastError: String? = null
        var verificationNote = ""
        var verified = false

        // Round 1: Initial Thinking & Model Search Decision
        val stage1 = thinkBeforeSearch(
            userText = trimmed,
            recentHistory = recentHistory,
            provider = provider,
            thinkingLevel = thinkingLevel,
            onThinkDelta = { delta ->
                onPreThinkUpdate(delta)
            },
        )

        if (!stage1.needSearch) {
            val directBlocks = buildList {
                if (stage1.thoughts.isNotBlank()) {
                    add(
                        AssistantBlock(
                            id = preThinkBlockId,
                            kind = "thinking",
                            content = stage1.thoughts,
                            durationMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L),
                            startTimeMs = startedAtMs,
                        ),
                    )
                }
            }
            val directContext = if (stage1.thoughts.isNotBlank()) {
                "\n\n<stage1_initial_thinking>\n${stage1.thoughts}\n</stage1_initial_thinking>"
            } else {
                ""
            }
            return PreSearchOutcome(
                result = WebSearchResult("", usedProvider, emptyList()),
                modelContextBlock = directContext,
                uiBlocks = directBlocks,
            )
        }

        if (stage1.thoughts.isNotBlank()) {
            accumulatedThoughts.append("[Round 1 - Initial Thinking]\n").append(stage1.thoughts)
        }

        var pendingQueries = stage1.queries.ifEmpty {
            listOf(trimmed.replace('\n', ' ').trim().take(160))
        }

        val searchStartedAt = System.currentTimeMillis()

        for (round in 1..MAX_ROUNDS) {
            val roundLabel = if (round == 1) "" else " (Retry $round/$MAX_ROUNDS)"
            onSearchStart("${pendingQueries.first()}$roundLabel")

            for (q in pendingQueries.take(2)) {
                if (q !in allQueries) allQueries.add(q)
                val res = PreWebSearchService.search(
                    context = context,
                    query = q,
                    maxResults = 8,
                    browserTabPool = browserTabPool,
                    browserOwnerId = browserOwnerId,
                )
                usedProvider = res.providerUsed
                if (res.error != null) lastError = res.error
                for (item in res.items) {
                    if (seenUrls.add(item.url) && combinedItems.size < 12) {
                        combinedItems.add(item)
                    }
                }
            }

            // Think & Verify whether retrieved sources accurately answer the user's request
            val verification = verifyRetrievedEvidence(
                userText = trimmed,
                recentHistory = recentHistory,
                items = combinedItems,
                round = round,
                maxRounds = MAX_ROUNDS,
                provider = provider,
                thinkingLevel = thinkingLevel,
                onThinkDelta = { vDelta ->
                    val combinedPreview = buildString {
                        if (accumulatedThoughts.isNotEmpty()) {
                            append(accumulatedThoughts)
                            append("\n\n")
                        }
                        append("[Round $round - Verifying Answer]\n")
                        append(vDelta)
                    }
                    onPreThinkUpdate(combinedPreview)
                },
            )

            if (verification.thoughts.isNotBlank()) {
                if (accumulatedThoughts.isNotEmpty()) accumulatedThoughts.append("\n\n")
                accumulatedThoughts.append("[Round $round - Verification]\n").append(verification.thoughts)
            }
            verificationNote = verification.reason
            verified = verification.verified

            if (verified || round >= MAX_ROUNDS || verification.nextQueries.isEmpty()) {
                break
            }

            // Not verified yet: loop again with refined queries
            val freshQueries = verification.nextQueries.filter { it !in allQueries }
            pendingQueries = freshQueries.ifEmpty { verification.nextQueries }
        }

        val finalThoughts = accumulatedThoughts.toString().take(3200)
        if (finalThoughts.isNotBlank()) {
            onPreThinkUpdate(finalThoughts)
        }

        val combinedResult = WebSearchResult(
            query = allQueries.joinToString(" | "),
            providerUsed = usedProvider,
            items = combinedItems,
            error = if (combinedItems.isEmpty()) lastError else null,
        )
        val searchElapsedMs = (System.currentTimeMillis() - searchStartedAt).coerceAtLeast(1L)

        val argsJson = JSONObject().apply {
            put("query", combinedResult.query)
            put("provider", combinedResult.providerUsed.id)
            put("count", combinedResult.items.size)
            put("verified", verified)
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
                val badge = if (verified) "Verified · " else ""
                "${badge}Searched ${combinedResult.items.size} sources"
            } else {
                "Web search: no results"
            },
            toolName = "web_search",
            toolArgs = argsJson,
            durationMs = searchElapsedMs,
            startTimeMs = searchStartedAt,
        )

        val uiBlocks = buildList {
            if (finalThoughts.isNotBlank()) {
                add(
                    AssistantBlock(
                        id = preThinkBlockId,
                        kind = "thinking",
                        content = finalThoughts,
                        durationMs = (searchStartedAt - startedAtMs).coerceAtLeast(1L),
                        startTimeMs = startedAtMs,
                    ),
                )
            }
            add(searchBlock)
        }

        val modelContextBlock = buildModelContext(combinedResult, finalThoughts, verified, verificationNote)
        return PreSearchOutcome(
            result = combinedResult,
            modelContextBlock = modelContextBlock,
            uiBlocks = uiBlocks,
        )
    }

    internal data class Stage1Plan(
        val needSearch: Boolean,
        val thoughts: String,
        val queries: List<String>,
    )

    internal data class VerificationResult(
        val verified: Boolean,
        val reason: String,
        val thoughts: String,
        val nextQueries: List<String>,
    )

    private suspend fun thinkBeforeSearch(
        userText: String,
        recentHistory: List<LLMMessage>,
        provider: LLMProvider,
        thinkingLevel: ThinkingLevel,
        onThinkDelta: suspend (String) -> Unit,
    ): Stage1Plan {
        val contextTurns = formatRecentTurns(recentHistory)
        val prompt = buildString {
            if (contextTurns.isNotEmpty()) {
                append("Recent conversation:\n").append(contextTurns).append("\n\n")
            }
            append("Latest user request:\n").append(userText.take(1000))
        }

        val systemPrompt =
            "You are in Stage 1 (Initial Thinking & Search Decision). " +
                "Think step-by-step about the user's message and decide whether you need web search:\n" +
                "- Output `NEED_SEARCH: NO` ONLY for pure casual greetings (e.g. 'hi', 'hello'), thanks, or simple chit-chat.\n" +
                "- For ANY factual, technical, coding, product, pricing, news, local, or how-to question—or if any detail could be incomplete or outdated—you MUST output:\n" +
                "NEED_SEARCH: YES\n" +
                "SEARCH_QUERY: <1-2 focused web search queries>\n" +
                "QUERY RULES: Every SEARCH_QUERY MUST directly use the exact topic, names, and keywords from the user's message (plus context from recent conversation if it is a follow-up). NEVER invent unrelated topics (like random news) and NEVER add meta-words like 'reliable sources'.\n" +
                "Do NOT write the final user answer yet."

        val (thinkText, rawText) = streamThinkingCall(
            prompt = prompt,
            systemPrompt = systemPrompt,
            provider = provider,
            thinkingLevel = thinkingLevel,
            timeoutMs = STAGE1_TIMEOUT_MS,
            maxTokens = 512,
            onThinkDelta = onThinkDelta,
        )

        return extractStage1Plan(thinkText, rawText)
    }

    internal fun extractStage1Plan(thinkingStream: String, rawText: String): Stage1Plan {
        val queries = extractPlannedQueries(rawText)
        val needMatch = Regex("""(?im)^NEED_SEARCH:\s*(YES|NO)\b""").find(rawText)
        val needSearch = when {
            needMatch != null -> needMatch.groupValues[1].equals("YES", ignoreCase = true) || queries.isNotEmpty()
            else -> queries.isNotEmpty()
        }
        val cleanedRaw = rawText
            .lineSequence()
            .filterNot { it.trimStart().startsWith("NEED_SEARCH:", ignoreCase = true) }
            .joinToString("\n")
        val thoughts = extractInitialThoughts(thinkingStream, cleanedRaw)
        return Stage1Plan(needSearch = needSearch, thoughts = thoughts, queries = queries)
    }

    private suspend fun verifyRetrievedEvidence(
        userText: String,
        recentHistory: List<LLMMessage>,
        items: List<WebSearchItem>,
        round: Int,
        maxRounds: Int,
        provider: LLMProvider,
        thinkingLevel: ThinkingLevel,
        onThinkDelta: suspend (String) -> Unit,
    ): VerificationResult {
        if (items.isEmpty()) {
            return VerificationResult(
                verified = false,
                reason = "No web results retrieved in round $round.",
                thoughts = "No sources found; retrying with a broader search query.",
                nextQueries = listOf(userText.replace('\n', ' ').trim().take(100)),
            )
        }

        val evidenceSummary = buildString {
            items.forEachIndexed { idx, item ->
                append("[${idx + 1}] ${item.title}\nURL: ${item.url}\n")
                if (item.snippet.isNotBlank()) append("Snippet: ${item.snippet.take(350)}\n")
                if (item.pageExcerpt.isNotBlank()) append("Excerpt: ${item.pageExcerpt.take(550)}\n")
                append("\n")
            }
        }

        val contextTurns = formatRecentTurns(recentHistory)
        val prompt = buildString {
            if (contextTurns.isNotEmpty()) {
                append("Recent conversation:\n").append(contextTurns).append("\n\n")
            }
            append("User request:\n").append(userText.take(800)).append("\n\n")
            append("Retrieved web evidence (Round $round/$maxRounds):\n").append(evidenceSummary)
        }

        val systemPrompt =
            "You are in the Verification stage. Verify whether the retrieved web evidence is relevant and sufficient to accurately answer the user's request. " +
                "If the retrieved results already contain clear, relevant facts that answer the user's question, output VERIFIED: YES. " +
                "Output VERIFIED: NO ONLY if the results are off-topic, missing the core answer, or clearly contradictory. " +
                "At the end of your output, include these exact lines:\n" +
                "VERIFIED: YES or NO\n" +
                "REASON: <1 concise sentence>\n" +
                "If VERIFIED is NO, also include 1 improved query that stays strictly on the user's exact topic and keywords (never add meta-words like 'reliable sources'):\n" +
                "NEXT_QUERY: <refined search query>\n" +
                "Do NOT write the final user answer yet."

        val (thinkText, rawText) = streamThinkingCall(
            prompt = prompt,
            systemPrompt = systemPrompt,
            provider = provider,
            thinkingLevel = thinkingLevel,
            timeoutMs = VERIFY_TIMEOUT_MS,
            maxTokens = 512,
            onThinkDelta = onThinkDelta,
        )

        return parseVerificationResult(thinkText, rawText)
    }

    private suspend fun streamThinkingCall(
        prompt: String,
        systemPrompt: String,
        provider: LLMProvider,
        thinkingLevel: ThinkingLevel,
        timeoutMs: Long,
        maxTokens: Int,
        onThinkDelta: suspend (String) -> Unit,
    ): Pair<String, String> {
        val thinkSb = StringBuilder()
        val textSb = StringBuilder()
        val effectiveLevel = if (thinkingLevel.isEnabled) thinkingLevel else ThinkingLevel.MEDIUM

        withTimeoutOrNull(timeoutMs) {
            runCatching {
                var lastEmitLen = 0
                provider.streamMessage(
                    messages = listOf(LLMMessage(role = LLMMessage.Role.USER, content = prompt)),
                    systemPrompt = systemPrompt,
                    maxTokens = maxTokens,
                    temperature = 0.2,
                    tools = emptyList(),
                    thinkingLevel = effectiveLevel,
                ).catch {
                    // Graceful fallback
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
        return thinkSb.toString() to textSb.toString()
    }

    private fun formatRecentTurns(recentHistory: List<LLMMessage>): String =
        recentHistory.takeLast(4).mapNotNull { msg ->
            val roleLabel = when (msg.role) {
                LLMMessage.Role.USER -> "User"
                LLMMessage.Role.ASSISTANT -> "Assistant"
                else -> null
            } ?: return@mapNotNull null
            val text = msg.content.trim().take(240)
            if (text.isEmpty()) null else "$roleLabel: $text"
        }.joinToString("\n")

    internal fun parseVerificationResult(thinkingStream: String, rawText: String): VerificationResult {
        val verifiedMatch = Regex("""(?im)^VERIFIED:\s*(YES|NO)\b""").find(rawText)
        val verified = verifiedMatch?.groupValues?.get(1)?.equals("YES", ignoreCase = true) ?: true
        val reason = Regex("""(?im)^REASON:\s*(.+)$""").find(rawText)?.groupValues?.get(1)?.trim().orEmpty()
        val nextQueries = Regex("""(?im)^NEXT_QUERY:\s*(.+)$""").findAll(rawText)
            .map { it.groupValues[1].trim().trim('"', '\'', '`').take(140) }
            .filter { it.isNotBlank() }
            .distinct()
            .take(2)
            .toList()

        val cleanedText = rawText
            .lineSequence()
            .filterNot {
                val t = it.trimStart()
                t.startsWith("VERIFIED:", ignoreCase = true) ||
                    t.startsWith("REASON:", ignoreCase = true) ||
                    t.startsWith("NEXT_QUERY:", ignoreCase = true)
            }
            .joinToString("\n")
        val thoughts = extractInitialThoughts(thinkingStream, cleanedText)
        return VerificationResult(
            verified = verified,
            reason = reason,
            thoughts = thoughts,
            nextQueries = nextQueries,
        )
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

    private fun buildModelContext(
        result: WebSearchResult,
        initialThoughts: String,
        verified: Boolean,
        verificationNote: String,
    ): String {
        return buildString {
            if (initialThoughts.isNotBlank()) {
                append("\n\n<pre_search_and_verification_thinking>\n")
                append(initialThoughts)
                append("\n</pre_search_and_verification_thinking>")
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
                append("\n\n<web_search_results query=\"${result.query.replace("\"", "'")}\" provider=\"${result.providerUsed.id}\" verified=\"$verified\"")
                if (verificationNote.isNotBlank()) {
                    append(" verification_note=\"${verificationNote.replace("\"", "'")}\"")
                }
                append(">\n")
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
                append("Final Stage (Grounded Thinking & Answer): Live web search HAS ALREADY BEEN EXECUTED for this user message and the verified results are in <web_search_results> above. Review <pre_search_and_verification_thinking> and <web_search_results>, then think step-by-step:\n")
                append("1. CRITICAL: You MUST read and actively use the retrieved <web_search_results> above to shape your answer—even for greetings or simple prompts. NEVER dismiss the search as unnecessary or ignore the retrieved sources.\n")
                append("2. Verify key facts, best practices, dates, APIs, or numbers directly against the retrieved sources.\n")
                append("3. Fix any gaps or assumptions identified during verification.\n")
                append("4. Synthesize an intelligent, accurate, high-quality answer grounded in the sources and cite relevant sources inline (e.g. [1], [2]).\n")
                append("5. If anything remains uncertain even after retries, state it clearly—never fabricate details.\n")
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
