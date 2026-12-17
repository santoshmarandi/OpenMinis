package com.openminis.app.search

import com.openminis.app.data.model.LLMMessage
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
    fun shouldRewriteQuery_handlesDirectVsFollowUpPrompts() {
        assertFalse(PreWebSearchRunner.shouldRewriteQuery("Qwen3 4B benchmark", emptyList()))
        val history = listOf(LLMMessage(role = LLMMessage.Role.USER, content = "Tell me about Qwen3"))
        assertTrue(PreWebSearchRunner.shouldRewriteQuery("uska price kya hai?", history))
        assertTrue(PreWebSearchRunner.shouldRewriteQuery("Compare it with Llama 4", history))
    }
}
