package com.openminis.app.search

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class WebSearchProvider(val id: String, val displayName: String) {
    INBUILT_BROWSER("inbuilt_browser", "Minis Inbuilt Browser (Default)"),
    DUCKDUCKGO("duckduckgo", "DuckDuckGo (Free, No Key)"),
    TAVILY("tavily", "Tavily API"),
    BRAVE("brave", "Brave Search API"),
    SEARXNG("searxng", "SearXNG (Self-hosted)");

    companion object {
        fun fromId(id: String?): WebSearchProvider =
            entries.firstOrNull { it.id == id } ?: INBUILT_BROWSER
    }
}

/**
 * Settings for Automatic Pre-Search & Grounded Thinking.
 * Stored in `agent_settings` alongside [com.openminis.app.tools.AgentToolSwitch].
 */
object WebSearchSettings {
    private const val PREFS = "agent_settings"
    private const val KEY_ENABLED = "agent.pre_search.enabled"
    private const val KEY_PROVIDER = "agent.pre_search.provider"
    private const val KEY_API_KEY = "agent.pre_search.api_key"
    private const val KEY_SEARXNG_URL = "agent.pre_search.searxng_url"
    private const val KEY_FETCH_SNIPPETS = "agent.pre_search.fetch_snippets"

    private val _enabledFlow = MutableStateFlow(true)
    val enabledFlow: StateFlow<Boolean> = _enabledFlow.asStateFlow()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean {
        val value = prefs(context).getBoolean(KEY_ENABLED, true)
        if (_enabledFlow.value != value) _enabledFlow.value = value
        return value
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        _enabledFlow.value = enabled
    }

    fun toggleEnabled(context: Context): Boolean {
        val next = !isEnabled(context)
        setEnabled(context, next)
        return next
    }

    fun getProvider(context: Context): WebSearchProvider =
        WebSearchProvider.fromId(prefs(context).getString(KEY_PROVIDER, WebSearchProvider.INBUILT_BROWSER.id))

    fun setProvider(context: Context, provider: WebSearchProvider) {
        prefs(context).edit().putString(KEY_PROVIDER, provider.id).apply()
    }

    fun getApiKey(context: Context): String =
        prefs(context).getString(KEY_API_KEY, "") ?: ""

    fun setApiKey(context: Context, apiKey: String) {
        prefs(context).edit().putString(KEY_API_KEY, apiKey.trim()).apply()
    }

    fun getSearxngUrl(context: Context): String =
        prefs(context).getString(KEY_SEARXNG_URL, "") ?: ""

    fun setSearxngUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_SEARXNG_URL, url.trim().trimEnd('/')).apply()
    }

    fun isFetchSnippetsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FETCH_SNIPPETS, true)

    fun setFetchSnippetsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_FETCH_SNIPPETS, enabled).apply()
    }
}
