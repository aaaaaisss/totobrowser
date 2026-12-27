package io.github.aaaaaisss.toto.feature.browser

import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.aaaaaisss.toto.web.WebViewPool

/**
 * ブラウザ画面。状態は [BrowserViewModel] が所有し、ここは表示と操作の転送だけ。
 * WebViewの実体は [WebViewPool] が保持し、選択タブだけを差し替えて表示する。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(viewModel: BrowserViewModel, pool: WebViewPool) {
    val state by viewModel.state.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    var showTabs by remember { mutableStateOf(false) }

    // ViewModelからの命令を実行して消費する（一方向）。
    LaunchedEffect(state.command?.seq) {
        val command = state.command ?: return@LaunchedEffect
        when (command) {
            is BrowserViewModel.Command.Load -> pool.load(command.tabId, command.url)
            is BrowserViewModel.Command.Back -> pool.goBack(command.tabId)
            is BrowserViewModel.Command.Forward -> pool.goForward(command.tabId)
            is BrowserViewModel.Command.Reload -> pool.reload(command.tabId)
            is BrowserViewModel.Command.Stop -> pool.stopLoading(command.tabId)
            is BrowserViewModel.Command.CloseSessions ->
                command.tabIds.forEach(pool::close)
        }
        viewModel.onCommandConsumed(command.seq)
    }

    LaunchedEffect(state.settings) {
        pool.applySettings(state.settings)
    }

    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.onMessageShown()
    }

    BackHandler(enabled = state.canGoBack) {
        viewModel.goBack()
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            AddressBar(
                state = state,
                onSubmit = viewModel::submitAddress,
                onBack = viewModel::goBack,
                onForward = viewModel::goForward,
                onReloadOrStop = {
                    if (state.isLoading) viewModel.stopLoading() else viewModel.reload()
                },
                onShowTabs = { showTabs = true },
            )
            if (state.isLoading) {
                LinearProgressIndicator(
                    progress = { state.progress / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Box(modifier = Modifier.fillMaxSize()) {
                AndroidView(
                    factory = { context -> FrameLayout(context) },
                    update = { container -> pool.showIn(container, state.selectedTab) },
                    modifier = Modifier.fillMaxSize(),
                )
                if (state.selectedTab.isHome) {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("ととぶらうざ", style = MaterialTheme.typography.headlineMedium)
                        Text(
                            "アドレスバーにURLか検索語を入力",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    if (showTabs) {
        ModalBottomSheet(
            onDismissRequest = { showTabs = false },
            sheetState = rememberModalBottomSheetState(),
        ) {
            TabSheet(
                state = state,
                onSelect = { id ->
                    viewModel.selectTab(id)
                    showTabs = false
                },
                onClose = viewModel::closeTab,
                onNewTab = {
                    viewModel.newTab()
                    showTabs = false
                },
                onAdBlockingChange = viewModel::setAdBlockingEnabled,
                onDarkModeChange = viewModel::setDarkMode,
                onCyclePlaybackRate = viewModel::cyclePlaybackRate,
            )
        }
    }
}

@Composable
private fun AddressBar(
    state: BrowserViewModel.UiState,
    onSubmit: (String) -> Unit,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onReloadOrStop: () -> Unit,
    onShowTabs: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    var editing by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }

    // 編集中でなければ、選択タブの現在URLを表示する（真実はViewModel側）。
    LaunchedEffect(state.selectedTab.id, state.selectedTab.url, editing) {
        if (!editing) {
            text = if (state.selectedTab.isHome) "" else state.selectedTab.url
        }
    }

    Surface(tonalElevation = 2.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, enabled = state.canGoBack) { Text("←") }
            IconButton(onClick = onForward, enabled = state.canGoForward) { Text("→") }
            IconButton(onClick = onReloadOrStop) {
                Text(if (state.isLoading) "✕" else "↻")
            }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier
                    .weight(1f)
                    .onFocusChanged { focusState ->
                        editing = focusState.isFocused
                        if (focusState.isFocused && state.selectedTab.isHome) text = ""
                    },
                singleLine = true,
                placeholder = { Text("URLまたは検索") },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(
                    onGo = {
                        onSubmit(text)
                        focusManager.clearFocus()
                    },
                ),
            )
            IconButton(onClick = onShowTabs) {
                Text(state.tabList.tabs.size.toString())
            }
        }
    }
}

@Composable
private fun TabSheet(
    state: BrowserViewModel.UiState,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
    onNewTab: () -> Unit,
    onAdBlockingChange: (Boolean) -> Unit,
    onDarkModeChange: (Boolean) -> Unit,
    onCyclePlaybackRate: () -> Unit,
) {
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("タブ", style = MaterialTheme.typography.titleMedium)
            Box(modifier = Modifier.weight(1f))
            TextButton(onClick = onNewTab) { Text("＋ 新規タブ") }
        }
        LazyColumn {
            items(state.tabList.tabs, key = { it.id }) { tab ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(tab.id) }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = tab.title.ifBlank { if (tab.isHome) "ホーム" else tab.url },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = if (tab.id == state.selectedTab.id) {
                                MaterialTheme.typography.titleSmall
                            } else {
                                MaterialTheme.typography.bodyMedium
                            },
                        )
                        Text(
                            text = tab.url,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { onClose(tab.id) }) { Text("✕") }
                }
            }
        }
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        SettingRow(
            label = "広告ブロック（新規タブから反映）",
            checked = state.settings.adBlockingEnabled,
            onCheckedChange = onAdBlockingChange,
        )
        SettingRow(
            label = "ダークモード（動画ページは除外）",
            checked = state.settings.darkMode,
            onCheckedChange = onDarkModeChange,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("再生速度", modifier = Modifier.weight(1f))
            TextButton(onClick = onCyclePlaybackRate) {
                Text("${state.settings.playbackRate}×")
            }
        }
    }
}

@Composable
private fun SettingRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
