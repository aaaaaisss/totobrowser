package io.github.aaaaaisss.toto.feature.browser

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.aaaaaisss.toto.core.model.Settings
import io.github.aaaaaisss.toto.core.model.Tab
import io.github.aaaaaisss.toto.core.model.TabList
import io.github.aaaaaisss.toto.core.url.UrlPolicy
import io.github.aaaaaisss.toto.data.BrowserRepository
import io.github.aaaaaisss.toto.data.DownloadRequest
import io.github.aaaaaisss.toto.data.Downloads
import io.github.aaaaaisss.toto.data.PersistedState
import io.github.aaaaaisss.toto.web.TabSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * 状態の所有者（docs/DESIGN.md 原則1）。
 * タブ・選択・設定・進捗・履歴可否はここが持ち、WebViewPoolは実行と報告だけをする。
 * Poolへの命令は seq 付き [Command] として一方向に流し、UIが実行して消費する。
 */
class BrowserViewModel(
    private val appContext: Context,
    private val repository: BrowserRepository,
) : ViewModel(), TabSession.Callbacks {

    sealed interface Command {
        val seq: Long
        data class Load(override val seq: Long, val tabId: String, val url: String) : Command
        data class Back(override val seq: Long, val tabId: String) : Command
        data class Forward(override val seq: Long, val tabId: String) : Command
        data class Reload(override val seq: Long, val tabId: String) : Command
        data class Stop(override val seq: Long, val tabId: String) : Command
        data class CloseSessions(override val seq: Long, val tabIds: List<String>) : Command
    }

    data class UiState(
        val tabList: TabList,
        val settings: Settings = Settings(),
        val progressByTab: Map<String, Int> = emptyMap(),
        val historyByTab: Map<String, Pair<Boolean, Boolean>> = emptyMap(),
        val command: Command? = null,
        val message: String? = null,
        val restored: Boolean = false,
    ) {
        val selectedTab: Tab get() = tabList.selected
        val progress: Int get() = progressByTab[selectedTab.id] ?: 100
        val isLoading: Boolean get() = progress in 1..99
        val canGoBack: Boolean get() = historyByTab[selectedTab.id]?.first ?: false
        val canGoForward: Boolean get() = historyByTab[selectedTab.id]?.second ?: false
    }

    private var nextSeq = 1L
    private val initialTabId = newTabId()

    private val _state = MutableStateFlow(
        UiState(tabList = TabList.of(Tab(id = initialTabId))),
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            when (val result = repository.load()) {
                is BrowserRepository.LoadResult.Loaded -> {
                    val restored = TabList.restore(
                        result.state.tabs, result.state.selectedId, Tab(id = newTabId()),
                    )
                    _state.update {
                        it.copy(
                            tabList = restored,
                            settings = result.state.settings,
                            restored = true,
                            command = Command.CloseSessions(nextSeq++, listOf(initialTabId)),
                        )
                    }
                }
                is BrowserRepository.LoadResult.Fresh -> {
                    _state.update { it.copy(restored = true) }
                    persist()
                }
                is BrowserRepository.LoadResult.RecoveredFromCorruption -> {
                    _state.update {
                        it.copy(
                            restored = true,
                            message = "保存データが壊れていたため初期状態で開始しました（原文は退避済み）",
                        )
                    }
                    persist()
                }
            }
        }
    }

    // ---- ユーザー操作 ----

    fun submitAddress(input: String) {
        val url = UrlPolicy.resolveInput(input, _state.value.settings.searchTemplate)
        val tabId = _state.value.selectedTab.id
        _state.update {
            it.copy(
                tabList = it.tabList.update(tabId) { tab -> tab.copy(url = url, title = "") },
                command = Command.Load(nextSeq++, tabId, url),
            )
        }
        persist()
    }

    /** 外部インテント等のURLを開く。ホーム表示中ならそのタブを使い、そうでなければ新規タブ。 */
    fun openExternalUrl(url: String) {
        val current = _state.value.selectedTab
        if (current.isHome) {
            _state.update {
                it.copy(
                    tabList = it.tabList.update(current.id) { tab -> tab.copy(url = url) },
                    command = Command.Load(nextSeq++, current.id, url),
                )
            }
        } else {
            val tab = Tab(id = newTabId(), url = url)
            _state.update {
                it.copy(
                    tabList = it.tabList.add(tab),
                    command = Command.Load(nextSeq++, tab.id, url),
                )
            }
        }
        persist()
    }

    fun newTab() {
        val tab = Tab(id = newTabId())
        _state.update { it.copy(tabList = it.tabList.add(tab)) }
        persist()
    }

    fun selectTab(id: String) {
        _state.update { it.copy(tabList = it.tabList.select(id)) }
        persist()
    }

    fun closeTab(id: String) {
        val wasLast = _state.value.tabList.tabs.size == 1
        _state.update {
            it.copy(
                tabList = it.tabList.close(id),
                progressByTab = it.progressByTab - id,
                historyByTab = it.historyByTab - id,
                command = if (wasLast) {
                    Command.Load(nextSeq++, id, Tab.HOME_URL)
                } else {
                    Command.CloseSessions(nextSeq++, listOf(id))
                },
            )
        }
        persist()
    }

    fun goBack() = emit { Command.Back(nextSeq++, it) }
    fun goForward() = emit { Command.Forward(nextSeq++, it) }
    fun reload() = emit { Command.Reload(nextSeq++, it) }
    fun stopLoading() = emit { Command.Stop(nextSeq++, it) }

    private fun emit(build: (String) -> Command) {
        _state.update { it.copy(command = build(it.selectedTab.id)) }
    }

    fun onCommandConsumed(seq: Long) {
        _state.update { if (it.command?.seq == seq) it.copy(command = null) else it }
    }

    fun onMessageShown() {
        _state.update { it.copy(message = null) }
    }

    // ---- 設定 ----

    fun setAdBlockingEnabled(enabled: Boolean) = updateSettings { it.copy(adBlockingEnabled = enabled) }
    fun setDarkMode(enabled: Boolean) = updateSettings { it.copy(darkMode = enabled) }
    fun cyclePlaybackRate() = updateSettings {
        it.copy(playbackRate = Settings.nextPlaybackRate(it.playbackRate))
    }

    private fun updateSettings(transform: (Settings) -> Settings) {
        _state.update { it.copy(settings = transform(it.settings).normalized()) }
        persist()
    }

    // ---- TabSession.Callbacks（WebViewからの報告） ----

    override fun onUrlChanged(tabId: String, url: String) {
        _state.update {
            it.copy(tabList = it.tabList.update(tabId) { tab -> tab.copy(url = url) })
        }
        persist()
    }

    override fun onTitleChanged(tabId: String, title: String) {
        _state.update {
            it.copy(tabList = it.tabList.update(tabId) { tab -> tab.copy(title = title) })
        }
        persist()
    }

    override fun onProgress(tabId: String, progress: Int) {
        _state.update { it.copy(progressByTab = it.progressByTab + (tabId to progress)) }
    }

    override fun onHistoryChanged(tabId: String, canGoBack: Boolean, canGoForward: Boolean) {
        _state.update {
            it.copy(historyByTab = it.historyByTab + (tabId to (canGoBack to canGoForward)))
        }
    }

    override fun onExternalScheme(tabId: String, url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { appContext.startActivity(intent) }
            .onFailure {
                _state.update { it.copy(message = "開けるアプリがありません: $url") }
            }
    }

    override fun onDownload(tabId: String, request: DownloadRequest) {
        val id = runCatching { Downloads.enqueue(appContext, request) }.getOrNull()
        _state.update {
            it.copy(
                message = if (id != null) {
                    "ダウンロード開始: ${request.fileName}"
                } else {
                    "ダウンロードできませんでした: ${request.fileName}"
                },
            )
        }
    }

    override fun onLinkLongPressed(tabId: String, url: String) {
        // 第2弾でリンクメニュー化する。今は新規タブで開く。
        val tab = Tab(id = newTabId(), url = url)
        _state.update {
            it.copy(
                tabList = it.tabList.add(tab),
                command = Command.Load(nextSeq++, tab.id, url),
            )
        }
        persist()
    }

    // ---- 永続化 ----

    private fun persist() {
        val snapshot = _state.value
        if (!snapshot.restored) return
        viewModelScope.launch {
            repository.save(
                PersistedState(
                    tabs = snapshot.tabList.tabs,
                    selectedId = snapshot.tabList.selectedId,
                    settings = snapshot.settings,
                ),
            )
        }
    }

    private fun newTabId(): String = UUID.randomUUID().toString()

    companion object {
        fun factory(context: Context): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    val app = context.applicationContext
                    return BrowserViewModel(app, BrowserRepository(app)) as T
                }
            }
    }
}
