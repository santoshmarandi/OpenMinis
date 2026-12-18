package com.openminis.app.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreWebSearchServiceTest {

    @Test
    fun parseDuckDuckGoHtml_extractsTitleUnwrappedUrlAndSnippet() {
        val html = """
            <div class="result results_links results_links_deep web-result">
              <h2 class="result__title">
                <a rel="nofollow" class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fqwen3&amp;rut=abc">Qwen3 Coder <b>35B</b> Guide</a>
              </h2>
              <a class="result__snippet" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fqwen3">Fast local coding model &amp; benchmarks.</a>
            </div>
        """.trimIndent()

        val items = PreWebSearchService.parseDuckDuckGoHtml(html, maxResults = 5)
        assertEquals(1, items.size)
        assertEquals("Qwen3 Coder 35B Guide", items[0].title)
        assertEquals("https://example.com/qwen3", items[0].url)
        assertEquals("Fast local coding model & benchmarks.", items[0].snippet)
    }

    @Test
    fun extractReadableText_stripsScriptsStylesAndTags() {
        val html = """
            <html><head><style>body{color:red}</style><script>alert(1)</script></head>
            <body><nav>Menu</nav><main><h1>Hello World</h1><p>OpenMinis &amp; Qwen.</p></main></body></html>
        """.trimIndent()

        val text = PreWebSearchService.extractReadableText(html, maxChars = 200)
        assertFalse(text.contains("alert(1)"))
        assertFalse(text.contains("color:red"))
        assertTrue(text.contains("Hello World"))
        assertTrue(text.contains("OpenMinis & Qwen."))
    }

    @Test
    fun extractPlannedQueries_parsesSearchQueryLines() {
        val raw = """
            <think>I should check the latest release notes and benchmarks for Qwen3 Coder 35B.</think>
            SEARCH_QUERY: Qwen3 Coder 35B release benchmarks
            SEARCH_QUERY: "Qwen3 Coder 35B parameters"
        """.trimIndent()

        val queries = PreWebSearchRunner.extractPlannedQueries(raw)
        assertEquals(
            listOf("Qwen3 Coder 35B release benchmarks", "Qwen3 Coder 35B parameters"),
            queries,
        )
    }

    @Test
    fun extractInitialThoughts_stripsSearchQueryLinesAndThinkTags() {
        val raw = "<think>Need to verify current price.</think>\nSEARCH_QUERY: Pixel 9 price India"
        val thoughts = PreWebSearchRunner.extractInitialThoughts("", raw)
        assertEquals("Need to verify current price.", thoughts)
    }

    @Test
    fun parseVerificationResult_extractsNoAndNextQuery() {
        val raw = """
            The snippet only shows 2024 specs, not 2026 pricing.
            VERIFIED: NO
            REASON: Missing current 2026 pricing details.
            NEXT_QUERY: Qwen3 Coder 35B API pricing 2026
        """.trimIndent()

        val res = PreWebSearchRunner.parseVerificationResult("", raw)
        assertFalse(res.verified)
        assertEquals("Missing current 2026 pricing details.", res.reason)
        assertEquals(listOf("Qwen3 Coder 35B API pricing 2026"), res.nextQueries)
    }

    @Test
    fun extractStage1Plan_respectsNeedSearchNoAndYes() {
        val noRaw = "<think>Simple greeting, no search needed.</think>\nNEED_SEARCH: NO"
        val noPlan = PreWebSearchRunner.extractStage1Plan("", noRaw)
        assertFalse(noPlan.needSearch)
        assertTrue(noPlan.queries.isEmpty())

        val yesRaw = "<think>Need current Dhanbad weather.</think>\nNEED_SEARCH: YES\nSEARCH_QUERY: Dhanbad weather today"
        val yesPlan = PreWebSearchRunner.extractStage1Plan("", yesRaw)
        assertTrue(yesPlan.needSearch)
        assertEquals(listOf("Dhanbad weather today"), yesPlan.queries)
    }
}
