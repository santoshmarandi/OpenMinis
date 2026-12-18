package com.openminis.app.search

import android.content.Context
import com.openminis.app.browser.BrowserAction
import com.openminis.app.browser.BrowserActionInput
import com.openminis.app.browser.BrowserTabPool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class WebSearchItem(
    val title: String,
    val url: String,
    val snippet: String,
    val pageExcerpt: String = "",
)

data class WebSearchResult(
    val query: String,
    val providerUsed: WebSearchProvider,
    val items: List<WebSearchItem>,
    val error: String? = null,
)

/**
 * Lightweight, zero-dependency HTTP web search + readable page snippet fetcher.
 * Defaults to DuckDuckGo HTML (free, no API key required), with optional
 * Tavily, Brave Search, or self-hosted SearXNG configured in Settings.
 */
object PreWebSearchService {

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val client: OkHttpClient
        get() = com.openminis.app.network.NetworkHttp.client("pre_web_search", baseClient)

    private val basePageClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(4500, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .build()
    }

    private val pageClient: OkHttpClient
        get() = com.openminis.app.network.NetworkHttp.client("pre_web_search_page", basePageClient)

    suspend fun search(
        context: Context,
        query: String,
        maxResults: Int = 5,
        browserTabPool: BrowserTabPool? = null,
        browserOwnerId: String = "presearch",
    ): WebSearchResult = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return@withContext WebSearchResult(cleanQuery, WebSearchProvider.INBUILT_BROWSER, emptyList(), "Empty query")
        }

        val preferred = WebSearchSettings.getProvider(context)
        val apiKey = WebSearchSettings.getApiKey(context)
        val searxUrl = WebSearchSettings.getSearxngUrl(context)
        val fetchPages = WebSearchSettings.isFetchSnippetsEnabled(context)

        var usedProvider = preferred
        var items: List<WebSearchItem> = emptyList()
        var lastError: String? = null

        try {
            items = when (preferred) {
                WebSearchProvider.INBUILT_BROWSER -> {
                    if (browserTabPool != null) {
                        searchWithInbuiltBrowser(cleanQuery, maxResults, fetchPages, browserTabPool, browserOwnerId)
                    } else {
                        usedProvider = WebSearchProvider.DUCKDUCKGO
                        searchDuckDuckGo(cleanQuery, maxResults)
                    }
                }
                WebSearchProvider.TAVILY -> {
                    if (apiKey.isNotBlank()) searchTavily(cleanQuery, apiKey, maxResults)
                    else {
                        usedProvider = WebSearchProvider.DUCKDUCKGO
                        searchDuckDuckGo(cleanQuery, maxResults)
                    }
                }
                WebSearchProvider.BRAVE -> {
                    if (apiKey.isNotBlank()) searchBrave(cleanQuery, apiKey, maxResults)
                    else {
                        usedProvider = WebSearchProvider.DUCKDUCKGO
                        searchDuckDuckGo(cleanQuery, maxResults)
                    }
                }
                WebSearchProvider.SEARXNG -> {
                    if (searxUrl.isNotBlank()) searchSearxng(cleanQuery, searxUrl, maxResults)
                    else {
                        usedProvider = WebSearchProvider.DUCKDUCKGO
                        searchDuckDuckGo(cleanQuery, maxResults)
                    }
                }
                WebSearchProvider.DUCKDUCKGO -> searchDuckDuckGo(cleanQuery, maxResults)
            }
        } catch (e: Exception) {
            lastError = e.message
            // Graceful fallback to DuckDuckGo HTTP if the primary provider failed
            if (usedProvider != WebSearchProvider.DUCKDUCKGO) {
                try {
                    usedProvider = WebSearchProvider.DUCKDUCKGO
                    items = searchDuckDuckGo(cleanQuery, maxResults)
                    lastError = null
                } catch (fallbackErr: Exception) {
                    lastError = fallbackErr.message ?: lastError
                }
            }
        }

        if (items.isEmpty() && usedProvider != WebSearchProvider.DUCKDUCKGO) {
            try {
                usedProvider = WebSearchProvider.DUCKDUCKGO
                items = searchDuckDuckGo(cleanQuery, maxResults)
                if (items.isNotEmpty()) lastError = null
            } catch (fallbackErr: Exception) {
                lastError = fallbackErr.message ?: lastError
            }
        }

        if (fetchPages && items.isNotEmpty() &&
            usedProvider != WebSearchProvider.TAVILY &&
            usedProvider != WebSearchProvider.INBUILT_BROWSER
        ) {
            items = enrichWithPageExcerpts(items, maxPages = 4)
        }

        WebSearchResult(
            query = cleanQuery,
            providerUsed = usedProvider,
            items = items,
            error = if (items.isEmpty()) lastError else null,
        )
    }

    private suspend fun searchWithInbuiltBrowser(
        query: String,
        maxResults: Int,
        fetchPages: Boolean,
        browserTabPool: BrowserTabPool,
        browserOwnerId: String,
    ): List<WebSearchItem> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val candidates = listOf(
            "https://www.bing.com/search?q=$encoded",
            "https://html.duckduckgo.com/html/?q=$encoded",
            "https://lite.duckduckgo.com/lite/?q=$encoded",
        )

        val extractJs = """
            return (function() {
              const out = [];
              const seen = new Set();
              function pushItem(title, href, snippet) {
                if (!title || !href) return;
                const m = href.match(/[?&]uddg=([^&]+)/);
                if (m) {
                  try { href = decodeURIComponent(m[1]); } catch (_) {}
                }
                if (href.startsWith('//')) href = 'https:' + href;
                if (!href.startsWith('http') || href.includes('duckduckgo.com/y.js')) return;
                if (seen.has(href)) return;
                seen.add(href);
                out.push({ title: title.trim(), url: href, snippet: (snippet || '').trim() });
              }

              // Bing (desktop & mobile: <div class="b_algoheader"><a href="..."><h2>...</h2></a></div> or <h2><a>)
              const bingItems = document.querySelectorAll('li.b_algo');
              for (let i = 0; i < bingItems.length && out.length < $maxResults; i++) {
                const a = bingItems[i].querySelector('.b_algoheader a, h2 a, a[href^="http"]');
                const h2 = bingItems[i].querySelector('h2');
                const p = bingItems[i].querySelector('.b_caption p, p');
                if (a) {
                  const title = h2 ? h2.innerText : a.innerText;
                  pushItem(title, a.getAttribute('href') || '', p ? p.innerText : '');
                }
              }

              // DuckDuckGo HTML
              if (out.length === 0) {
                const ddgLinks = document.querySelectorAll('a.result__a');
                const ddgSnippets = document.querySelectorAll('.result__snippet');
                for (let i = 0; i < ddgLinks.length && out.length < $maxResults; i++) {
                  pushItem(ddgLinks[i].innerText, ddgLinks[i].getAttribute('href') || '', ddgSnippets[i] ? ddgSnippets[i].innerText : '');
                }
              }

              // DuckDuckGo Lite
              if (out.length === 0) {
                const liteLinks = document.querySelectorAll('a.result-link');
                const liteSnippets = document.querySelectorAll('td.result-snippet');
                for (let i = 0; i < liteLinks.length && out.length < $maxResults; i++) {
                  pushItem(liteLinks[i].innerText, liteLinks[i].getAttribute('href') || '', liteSnippets[i] ? liteSnippets[i].innerText : '');
                }
              }

              return JSON.stringify(out);
            })();
        """.trimIndent()

        var parsed: List<WebSearchItem> = emptyList()
        for (searchUrl in candidates) {
            val nav = runCatching {
                browserTabPool.execute(
                    BrowserActionInput(action = BrowserAction.NAVIGATE, url = searchUrl),
                    owner = browserOwnerId,
                )
            }.getOrNull()
            if (nav == null || !nav.success) continue

            val jsRes = runCatching {
                browserTabPool.execute(
                    BrowserActionInput(action = BrowserAction.EXECUTE_JS, script = extractJs),
                    owner = browserOwnerId,
                )
            }.getOrNull()
            if (jsRes == null || !jsRes.success || jsRes.text.isBlank()) continue

            parsed = runCatching {
                val raw = jsRes.text.trim()
                val arrJson = if (raw.startsWith("[")) raw else raw.substringAfter("[").let { "[$it" }
                val arr = JSONArray(arrJson)
                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val title = o.optString("title", "").trim()
                        val url = o.optString("url", "").trim()
                        val snippet = o.optString("snippet", "").trim()
                        if (title.isNotEmpty() && url.isNotEmpty()) {
                            add(WebSearchItem(title = title, url = url, snippet = snippet))
                        }
                    }
                }
            }.getOrDefault(emptyList())

            if (parsed.isNotEmpty()) break
        }

        if (!fetchPages || parsed.isEmpty()) return parsed

        return parsed.mapIndexed { idx, item ->
            if (idx < 4 && item.url.startsWith("http")) {
                val excerpt = withTimeoutOrNull(7000L) {
                    runCatching {
                        val open = browserTabPool.execute(
                            BrowserActionInput(action = BrowserAction.NAVIGATE, url = item.url),
                            owner = browserOwnerId,
                        )
                        if (!open.success) return@runCatching ""
                        val readable = browserTabPool.execute(
                            BrowserActionInput(action = BrowserAction.GET_READABLE),
                            owner = browserOwnerId,
                        )
                        if (readable.success) readable.text.trim().take(1600) else ""
                    }.getOrDefault("")
                }.orEmpty()
                item.copy(pageExcerpt = excerpt)
            } else {
                item
            }
        }
    }

    private fun searchDuckDuckGo(query: String, maxResults: Int): List<WebSearchItem> {
        val ddgItems = runCatching {
            val form = FormBody.Builder()
                .add("q", query)
                .add("kl", "wt-wt")
                .build()
            val request = Request.Builder()
                .url("https://html.duckduckgo.com/html/")
                .post(form)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()

            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) emptyList()
                else parseDuckDuckGoHtml(resp.body?.string().orEmpty(), maxResults)
            }
        }.getOrDefault(emptyList())

        if (ddgItems.isNotEmpty()) return ddgItems
        return searchBingHttp(query, maxResults)
    }

    private fun searchBingHttp(query: String, maxResults: Int): List<WebSearchItem> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("https://www.bing.com/search?q=$encoded")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Bing HTTP ${resp.code}")
            val html = resp.body?.string().orEmpty()
            return parseBingHtml(html, maxResults)
        }
    }

    internal fun parseBingHtml(html: String, maxResults: Int): List<WebSearchItem> {
        val results = mutableListOf<WebSearchItem>()
        val blockRegex = Regex(
            """<li[^>]*class="[^"]*\bb_algo\b[^"]*"[^>]*>(.*?)</li>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val linkRegex = Regex(
            """<a[^>]*href="(https?://[^"]+)"[^>]*>(.*?)</a>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val captionRegex = Regex(
            """<p[^>]*>(.*?)</p>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        for (bm in blockRegex.findAll(html)) {
            if (results.size >= maxResults) break
            val block = bm.groupValues[1]
            val algoHeader = block.substringAfter("b_algoheader", block)
            val lm = linkRegex.find(algoHeader) ?: linkRegex.find(block) ?: continue
            val url = lm.groupValues[1].replace("&amp;", "&")
            val title = cleanHtmlText(lm.groupValues[2])
            if (title.isBlank() || url.isBlank()) continue
            val snippet = captionRegex.find(block)?.let { cleanHtmlText(it.groupValues[1]) }.orEmpty()
            results.add(WebSearchItem(title = title, url = url, snippet = snippet))
        }
        return results
    }

    internal fun parseDuckDuckGoHtml(html: String, maxResults: Int): List<WebSearchItem> {
        val results = mutableListOf<WebSearchItem>()
        val titleLinkRegex = Regex(
            """<a[^>]*class="[^"]*result__a[^"]*"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val snippetRegex = Regex(
            """<a[^>]*class="[^"]*result__snippet[^"]*"[^>]*>(.*?)</a>|<div[^>]*class="[^"]*result__snippet[^"]*"[^>]*>(.*?)</div>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )

        val linkMatches = titleLinkRegex.findAll(html).toList()
        val snippetMatches = snippetRegex.findAll(html).toList()

        for (i in linkMatches.indices) {
            if (results.size >= maxResults) break
            val m = linkMatches[i]
            val rawHref = m.groupValues[1]
            val resolvedUrl = unwrapDuckDuckGoUrl(rawHref)
            if (resolvedUrl.isBlank() || resolvedUrl.contains("duckduckgo.com/y.js")) continue

            val title = cleanHtmlText(m.groupValues[2])
            if (title.isBlank()) continue

            val snippetHtml = snippetMatches.getOrNull(i)?.let { sm ->
                sm.groupValues[1].ifEmpty { sm.groupValues[2] }
            }.orEmpty()
            val snippet = cleanHtmlText(snippetHtml)

            results.add(WebSearchItem(title = title, url = resolvedUrl, snippet = snippet))
        }
        return results
    }

    private fun unwrapDuckDuckGoUrl(href: String): String {
        val unescaped = href.replace("&amp;", "&")
        val uddgIndex = unescaped.indexOf("uddg=")
        if (uddgIndex >= 0) {
            val start = uddgIndex + 5
            val end = unescaped.indexOf('&', start).let { if (it < 0) unescaped.length else it }
            val encoded = unescaped.substring(start, end)
            return runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(unescaped)
        }
        return if (unescaped.startsWith("//")) "https:$unescaped" else unescaped
    }

    private fun searchTavily(query: String, apiKey: String, maxResults: Int): List<WebSearchItem> {
        val payload = JSONObject().apply {
            put("api_key", apiKey)
            put("query", query)
            put("search_depth", "basic")
            put("max_results", maxResults)
            put("include_answer", false)
            put("include_raw_content", false)
        }
        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder()
            .url("https://api.tavily.com/search")
            .post(body)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Tavily HTTP ${resp.code}")
            val json = JSONObject(resp.body?.string().orEmpty())
            val arr = json.optJSONArray("results") ?: JSONArray()
            return buildList {
                for (i in 0 until minOf(arr.length(), maxResults)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val title = o.optString("title", "").trim()
                    val url = o.optString("url", "").trim()
                    val content = o.optString("content", "").trim()
                    if (title.isNotEmpty() && url.isNotEmpty()) {
                        add(WebSearchItem(title = title, url = url, snippet = content))
                    }
                }
            }
        }
    }

    private fun searchBrave(query: String, apiKey: String, maxResults: Int): List<WebSearchItem> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("https://api.search.brave.com/res/v1/web/search?q=$encoded&count=$maxResults")
            .header("Accept", "application/json")
            .header("X-Subscription-Token", apiKey)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Brave HTTP ${resp.code}")
            val json = JSONObject(resp.body?.string().orEmpty())
            val arr = json.optJSONObject("web")?.optJSONArray("results") ?: JSONArray()
            return buildList {
                for (i in 0 until minOf(arr.length(), maxResults)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val title = o.optString("title", "").trim()
                    val url = o.optString("url", "").trim()
                    val desc = o.optString("description", "").trim()
                    if (title.isNotEmpty() && url.isNotEmpty()) {
                        add(WebSearchItem(title = title, url = url, snippet = desc))
                    }
                }
            }
        }
    }

    private fun searchSearxng(query: String, baseUrl: String, maxResults: Int): List<WebSearchItem> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("$baseUrl/search?q=$encoded&format=json")
            .header("User-Agent", USER_AGENT)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("SearXNG HTTP ${resp.code}")
            val json = JSONObject(resp.body?.string().orEmpty())
            val arr = json.optJSONArray("results") ?: JSONArray()
            return buildList {
                for (i in 0 until minOf(arr.length(), maxResults)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val title = o.optString("title", "").trim()
                    val url = o.optString("url", "").trim()
                    val content = o.optString("content", "").trim()
                    if (title.isNotEmpty() && url.isNotEmpty()) {
                        add(WebSearchItem(title = title, url = url, snippet = content))
                    }
                }
            }
        }
    }

    private suspend fun enrichWithPageExcerpts(
        items: List<WebSearchItem>,
        maxPages: Int,
    ): List<WebSearchItem> = coroutineScope {
        val enriched = items.mapIndexed { idx, item ->
            if (idx < maxPages && (item.url.startsWith("http://") || item.url.startsWith("https://"))) {
                async(Dispatchers.IO) {
                    val excerpt = withTimeoutOrNull(4000L) { fetchReadableExcerpt(item.url) }.orEmpty()
                    item.copy(pageExcerpt = excerpt)
                }
            } else {
                async { item }
            }
        }
        enriched.awaitAll()
    }

    private fun fetchReadableExcerpt(url: String): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml")
            .build()
        return runCatching {
            pageClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                val contentType = resp.header("Content-Type").orEmpty()
                if (contentType.isNotEmpty() && !contentType.contains("html") && !contentType.contains("text")) {
                    return@use ""
                }
                val raw = resp.body?.source()?.let { src ->
                    src.request(128 * 1024L)
                    src.buffer.clone().readUtf8()
                }.orEmpty()
                extractReadableText(raw, maxChars = 1100)
            }
        }.getOrDefault("")
    }

    private val stripNoiseRegex = Regex(
        """<(script|style|noscript|svg|nav|header|footer)[^>]*>.*?</\1>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val tagRegex = Regex("""<[^>]+>""")
    private val whitespaceRegex = Regex("""\s+""")

    internal fun extractReadableText(html: String, maxChars: Int = 1100): String {
        if (html.isBlank()) return ""
        val noNoise = stripNoiseRegex.replace(html, " ")
        val text = cleanHtmlText(noNoise)
        return if (text.length <= maxChars) text else text.take(maxChars).trimEnd() + "..."
    }

    internal fun cleanHtmlText(raw: String): String {
        if (raw.isBlank()) return ""
        val noTags = tagRegex.replace(raw, " ")
        val decoded = noTags
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
        return whitespaceRegex.replace(decoded, " ").trim()
    }
}
