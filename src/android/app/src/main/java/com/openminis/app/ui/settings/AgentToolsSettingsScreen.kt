package com.openminis.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.launch
import com.openminis.app.R
import com.openminis.app.notification.NotificationPermissionFlow
import com.openminis.app.tools.AgentToolSwitch

/**
 * [T-tools-granular-switches] Settings › Agent Runtime › Tools — port of iOS
 * `ToolsSettingsView`.
 *
 * One switch per optional capability. The switches gate the tool SCHEMA, so a
 * disabled tool is not merely refused at call time — the model never sees it
 * and cannot plan around it. The remaining tools (shell, files, memory) are
 * core to the agent and deliberately have no switch.
 *
 * The title stays "Tools" in English to sit alongside Skills and Memory in the
 * Agent Runtime section; locales whose bare "tools" reads as hardware render
 * it as "available tools" instead.
 */
@Composable
fun AgentToolsSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var browserEnabled by remember {
        mutableStateOf(AgentToolSwitch.BROWSER.isEnabled(context))
    }
    var userAskEnabled by remember {
        mutableStateOf(com.openminis.app.agent.userask.UserAskSettings.isEnabled(context))
    }
    var userAskTimeout by remember {
        mutableStateOf(com.openminis.app.agent.userask.UserAskSettings.timeoutMinutes(context))
    }
    var userAskNotify by remember {
        mutableStateOf(com.openminis.app.agent.userask.UserAskSettings.notifyInBackground(context))
    }
    var showWaitPicker by remember { mutableStateOf(false) }
    var preSearchEnabled by remember {
        mutableStateOf(com.openminis.app.search.WebSearchSettings.isEnabled(context))
    }
    var preSearchProvider by remember {
        mutableStateOf(com.openminis.app.search.WebSearchSettings.getProvider(context))
    }
    var preSearchFetchSnippets by remember {
        mutableStateOf(com.openminis.app.search.WebSearchSettings.isFetchSnippetsEnabled(context))
    }
    var preSearchApiKey by remember {
        mutableStateOf(com.openminis.app.search.WebSearchSettings.getApiKey(context))
    }
    var preSearchSearxngUrl by remember {
        mutableStateOf(com.openminis.app.search.WebSearchSettings.getSearxngUrl(context))
    }
    var showSearchProviderPicker by remember { mutableStateOf(false) }
    var showSearchConfigDialog by remember { mutableStateOf(false) }
    // [PAR-261102-03] Whether the notify switch can do what it says. Looked at
    // again on every return, since system settings reports nothing back.
    val notifyScope = androidx.compose.runtime.rememberCoroutineScope()
    var notifyGranted by remember { mutableStateOf(NotificationPermissionFlow.isGranted(context)) }
    var notifyWaiting by remember { mutableStateOf(false) }
    val notifyHeld by com.openminis.app.notification.UserAskNotifier.heldForPermission.collectAsState()
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                notifyGranted = NotificationPermissionFlow.isGranted(context)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val waitForNotifyPermission: (suspend () -> Unit) -> Unit = { ask ->
        notifyWaiting = true
        notifyScope.launch {
            try {
                ask()
            } finally {
                notifyGranted = NotificationPermissionFlow.isGranted(context)
                notifyWaiting = false
            }
        }
    }

    SettingsScaffold(title = stringResource(R.string.settings_agent_tools), onBack = onBack) {
        SettingsSection(
            footer = "Automatically searches the web before your model thinks and answers, improving accuracy on smaller or local models.",
        ) {
            SettingsSwitchRow(
                title = "Web Search Before Thinking",
                checked = preSearchEnabled,
                onCheckedChange = {
                    preSearchEnabled = it
                    com.openminis.app.search.WebSearchSettings.setEnabled(context, it)
                },
                showDivider = preSearchEnabled,
            )
            if (preSearchEnabled) {
                SettingsValueRow(
                    title = "Search Provider",
                    value = preSearchProvider.displayName,
                    onClick = { showSearchProviderPicker = true },
                    showDivider = true,
                )
                if (preSearchProvider == com.openminis.app.search.WebSearchProvider.TAVILY ||
                    preSearchProvider == com.openminis.app.search.WebSearchProvider.BRAVE
                ) {
                    SettingsValueRow(
                        title = "${preSearchProvider.displayName} Key",
                        value = if (preSearchApiKey.isBlank()) "Not set" else "••••" + preSearchApiKey.takeLast(4),
                        onClick = { showSearchConfigDialog = true },
                        showDivider = true,
                    )
                } else if (preSearchProvider == com.openminis.app.search.WebSearchProvider.SEARXNG) {
                    SettingsValueRow(
                        title = "SearXNG Base URL",
                        value = preSearchSearxngUrl.ifBlank { "Not set" },
                        onClick = { showSearchConfigDialog = true },
                        showDivider = true,
                    )
                }
                SettingsSwitchRow(
                    title = "Fetch Top Page Excerpts",
                    checked = preSearchFetchSnippets,
                    onCheckedChange = {
                        preSearchFetchSnippets = it
                        com.openminis.app.search.WebSearchSettings.setFetchSnippetsEnabled(context, it)
                    },
                    showDivider = false,
                )
            }
        }
        SettingsSection(footer = stringResource(R.string.agent_tools_browser_footer)) {
            SettingsSwitchRow(
                title = stringResource(R.string.agent_tools_browser),
                checked = browserEnabled,
                onCheckedChange = {
                    browserEnabled = it
                    AgentToolSwitch.BROWSER.setEnabled(context, it)
                },
                showDivider = false,
            )
        }
        // [T-port-user-ask] user_ask: on/off plus how long a question waits
        // (iOS ToolsSettingsView.userAskSections), and whether a question asked
        // while the app is away is posted as a notification.
        SettingsSection(footer = stringResource(R.string.user_ask_setting_footer)) {
            SettingsSwitchRow(
                title = stringResource(R.string.user_ask_setting_title),
                checked = userAskEnabled,
                onCheckedChange = {
                    userAskEnabled = it
                    com.openminis.app.agent.userask.UserAskSettings.setEnabled(context, it)
                },
                showDivider = userAskEnabled,
            )
            if (userAskEnabled) {
                SettingsValueRow(
                    title = stringResource(R.string.user_ask_setting_wait),
                    value = userAskWaitLabel(userAskTimeout),
                    onClick = { showWaitPicker = true },
                    showDivider = true,
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.user_ask_setting_notify),
                    subtitle = when {
                        !userAskNotify || notifyGranted -> null
                        notifyWaiting -> stringResource(R.string.user_ask_notify_waiting)
                        notifyHeld.isNotEmpty() -> stringResource(R.string.user_ask_notify_unsent)
                        else -> stringResource(R.string.user_ask_notify_no_permission)
                    },
                    checked = userAskNotify,
                    onCheckedChange = {
                        userAskNotify = it
                        com.openminis.app.agent.userask.UserAskSettings.setNotifyInBackground(context, it)
                        if (it && !notifyGranted && !notifyWaiting) {
                            waitForNotifyPermission { NotificationPermissionFlow.ensure(context) }
                        }
                    },
                    showDivider = userAskNotify && !notifyGranted && !notifyWaiting,
                )
                if (userAskNotify && !notifyGranted && !notifyWaiting) {
                    SettingsValueRow(
                        title = stringResource(R.string.user_ask_notify_open_settings),
                        value = "",
                        onClick = { waitForNotifyPermission { NotificationPermissionFlow.openSettings(context) } },
                        showDivider = false,
                    )
                }
            }
        }
        if (showSearchProviderPicker) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showSearchProviderPicker = false },
                title = { androidx.compose.material3.Text("Search Provider") },
                text = {
                    androidx.compose.foundation.layout.Column {
                        for (p in com.openminis.app.search.WebSearchProvider.entries) {
                            SettingsChoiceRow(
                                title = p.displayName,
                                selected = p == preSearchProvider,
                                onSelect = {
                                    preSearchProvider = p
                                    com.openminis.app.search.WebSearchSettings.setProvider(context, p)
                                    showSearchProviderPicker = false
                                },
                                showDivider = false,
                            )
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    androidx.compose.material3.TextButton(onClick = { showSearchProviderPicker = false }) {
                        androidx.compose.material3.Text(stringResource(R.string.user_ask_cancel))
                    }
                },
            )
        }
        if (showSearchConfigDialog) {
            val isSearx = preSearchProvider == com.openminis.app.search.WebSearchProvider.SEARXNG
            var draft by remember(showSearchConfigDialog) {
                mutableStateOf(if (isSearx) preSearchSearxngUrl else preSearchApiKey)
            }
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showSearchConfigDialog = false },
                title = {
                    androidx.compose.material3.Text(
                        if (isSearx) "SearXNG Base URL" else "${preSearchProvider.displayName} Key",
                    )
                },
                text = {
                    androidx.compose.material3.OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        singleLine = true,
                        placeholder = {
                            androidx.compose.material3.Text(
                                if (isSearx) "https://searx.example.com" else "Enter API key",
                            )
                        },
                    )
                },
                confirmButton = {
                    androidx.compose.material3.TextButton(onClick = {
                        if (isSearx) {
                            preSearchSearxngUrl = draft.trim().trimEnd('/')
                            com.openminis.app.search.WebSearchSettings.setSearxngUrl(context, preSearchSearxngUrl)
                        } else {
                            preSearchApiKey = draft.trim()
                            com.openminis.app.search.WebSearchSettings.setApiKey(context, preSearchApiKey)
                        }
                        showSearchConfigDialog = false
                    }) {
                        androidx.compose.material3.Text("Save")
                    }
                },
                dismissButton = {
                    androidx.compose.material3.TextButton(onClick = { showSearchConfigDialog = false }) {
                        androidx.compose.material3.Text(stringResource(R.string.user_ask_cancel))
                    }
                },
            )
        }
        if (showWaitPicker) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showWaitPicker = false },
                title = { androidx.compose.material3.Text(stringResource(R.string.user_ask_setting_wait)) },
                text = {
                    androidx.compose.foundation.layout.Column {
                        for (m in com.openminis.app.agent.userask.UserAskSettingsSpec.TIMEOUT_CHOICES) {
                            SettingsChoiceRow(
                                title = userAskWaitLabel(m),
                                selected = m == userAskTimeout,
                                onSelect = {
                                    userAskTimeout = m
                                    com.openminis.app.agent.userask.UserAskSettings.setTimeoutMinutes(context, m)
                                    showWaitPicker = false
                                },
                                showDivider = false,
                            )
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    androidx.compose.material3.TextButton(onClick = { showWaitPicker = false }) {
                        androidx.compose.material3.Text(stringResource(R.string.user_ask_cancel))
                    }
                },
            )
        }
        // [T-android-subagent-settings-parity] The agents switch is NOT here.
        //
        // It lives on Settings > Agents > Sub Agents, which is also where the
        // roster is configured — one place to look, and no second copy of the
        // switch to drift out of sync with it. Mirrors iOS, whose
        // ToolsSettingsView likewise only migrates the legacy key and shows no
        // agents row.
    }
}

/** "5 min", or "Indefinitely" for 0. */
@Composable
private fun userAskWaitLabel(minutes: Int): String =
    if (minutes == 0) stringResource(R.string.user_ask_setting_indefinitely)
    else stringResource(R.string.user_ask_setting_minutes, minutes)
