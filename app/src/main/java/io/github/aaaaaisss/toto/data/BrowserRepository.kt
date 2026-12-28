package io.github.aaaaaisss.toto.data

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.aaaaaisss.toto.CrashDiagnostics
import kotlinx.coroutines.flow.first

private val Context.browserDataStore by preferencesDataStore(
    name = "browser_state",
    // 保存ファイル自体が破損しても起動不能にならないよう、空の設定で置き換えて
    // 起動を継続する。置き換えで破損原文は失われるが、発生した事実は診断に残す。
    // CrashDiagnostics未初期化時はrecordが無効になるだけで、置き換え自体は行われる。
    corruptionHandler = ReplaceFileCorruptionHandler { exception ->
        CrashDiagnostics.record(
            "datastore_corrupt_replaced",
            "${exception.javaClass.name}: ${exception.message.orEmpty()}"
        )
        emptyPreferences()
    }
)

class BrowserRepository(private val context: Context) {
    private object Keys {
        val schemaVersion = intPreferencesKey("schema_version")
        val tabs = stringPreferencesKey("tabs")
        val selectedTab = stringPreferencesKey("selected_tab")
        val history = stringPreferencesKey("history")
        val bookmarks = stringPreferencesKey("bookmarks")
        val forceDark = booleanPreferencesKey("force_dark")
        val forceDarkInitialized = booleanPreferencesKey("force_dark_initialized")
        val darkModeExcludedHosts = stringPreferencesKey("dark_mode_excluded_hosts")
        val adBlock = booleanPreferencesKey("ad_block")
        val javascript = booleanPreferencesKey("javascript")
        val videoControlHosts = stringPreferencesKey("video_control_hosts")
        val videoPlaybackRate = floatPreferencesKey("video_playback_rate")
        val shortsAutoAdvance = booleanPreferencesKey("shorts_auto_advance")
    }

    /** 将来版データへの保存を止めた記録は、プロセス内で一度だけ残す（診断の溢れ防止）。 */
    @Volatile
    private var futureSchemaSaveBlockedRecorded = false

    suspend fun load(): BrowserPersistedState {
        val preferences = context.browserDataStore.data.first()
        // スキーマ版: 無い場合は旧形式（版0）。将来の移行判定に使う。
        val schemaVersion = preferences[Keys.schemaVersion] ?: 0
        val isFutureSchema = schemaVersion > CURRENT_SCHEMA_VERSION
        if (isFutureSchema) {
            // 新しい版で書かれたデータを旧版で読んでいる。ベストエフォートで読むが、
            // save()では上書きしない（読み取り専用）。未知の項目を落として
            // ダウングレード保存する事故を防ぐため。
            CrashDiagnostics.record(
                "schema_version_newer", "stored=$schemaVersion current=$CURRENT_SCHEMA_VERSION"
            )
        } else {
            // 将来版ではバックアップキー追加も含め一切書かない。
            // save()が止まる以上、破損値が上書きされる心配もない。
            backupCorruptValues(preferences)
        }
        // 旧版では初期値が OFF だったため、既存インストールは一度だけ ON へ移行する。
        val forceDarkPages = when {
            preferences[Keys.forceDarkInitialized] == true ->
                preferences[Keys.forceDark] ?: true
            isFutureSchema ->
                // 将来版データへ移行書き込みはしない。保存値があればそれを尊重する。
                preferences[Keys.forceDark] ?: true
            else -> {
                context.browserDataStore.edit { stored ->
                    stored[Keys.forceDark] = true
                    stored[Keys.forceDarkInitialized] = true
                }
                true
            }
        }
        return BrowserPersistedState(
            tabs = StateCodec.decodeTabs(preferences[Keys.tabs]).ifEmpty { listOf(BrowserTab()) },
            selectedTabId = preferences[Keys.selectedTab],
            history = StateCodec.decodeHistory(preferences[Keys.history]),
            bookmarks = StateCodec.decodeBookmarks(preferences[Keys.bookmarks]),
            settings = BrowserSettings(
                forceDarkPages = forceDarkPages,
                darkModeExcludedHosts = StateCodec.decodeStringList(preferences[Keys.darkModeExcludedHosts]),
                adBlockingEnabled = preferences[Keys.adBlock] ?: true,
                javascriptEnabled = preferences[Keys.javascript] ?: true,
                videoControlHosts = StateCodec.decodeStringList(preferences[Keys.videoControlHosts]),
                videoPlaybackRate = (preferences[Keys.videoPlaybackRate] ?: 1.0f).coerceIn(1.0f, 2.0f),
                shortsAutoAdvance = preferences[Keys.shortsAutoAdvance] ?: true
            )
        )
    }

    suspend fun save(state: BrowserUiState) {
        // シークレットタブはアプリ終了後に復元せず、履歴・通常タブだけを永続化する。
        val persistentTabs = state.tabs.filterNot { it.isPrivate }
        val persistentSelectedId = state.selectedTab?.takeUnless { it.isPrivate }?.id
            ?: persistentTabs.firstOrNull()?.id
        var blockedByFutureSchema: Int? = null
        context.browserDataStore.edit { preferences ->
            // load()の結果に依存せず、書き込み時点の保存版で判定する。
            // 将来版データは読み取り専用とし、既知キーも含めて一切上書きしない。
            val storedVersion = preferences[Keys.schemaVersion] ?: 0
            if (storedVersion > CURRENT_SCHEMA_VERSION) {
                blockedByFutureSchema = storedVersion
                return@edit
            }
            preferences[Keys.tabs] = StateCodec.encodeTabs(persistentTabs)
            if (persistentSelectedId != null) preferences[Keys.selectedTab] = persistentSelectedId
            else preferences.remove(Keys.selectedTab)
            preferences[Keys.history] = StateCodec.encodeHistory(state.history.take(500))
            preferences[Keys.bookmarks] = StateCodec.encodeBookmarks(state.bookmarks)
            preferences[Keys.forceDark] = state.settings.forceDarkPages
            preferences[Keys.forceDarkInitialized] = true
            preferences[Keys.darkModeExcludedHosts] =
                StateCodec.encodeStringList(state.settings.darkModeExcludedHosts)
            preferences[Keys.adBlock] = state.settings.adBlockingEnabled
            preferences[Keys.javascript] = state.settings.javascriptEnabled
            preferences[Keys.videoControlHosts] =
                StateCodec.encodeStringList(state.settings.videoControlHosts)
            preferences[Keys.videoPlaybackRate] = state.settings.videoPlaybackRate.coerceIn(1.0f, 2.0f)
            preferences[Keys.shortsAutoAdvance] = state.settings.shortsAutoAdvance
            preferences[Keys.schemaVersion] = CURRENT_SCHEMA_VERSION
        }
        blockedByFutureSchema?.let { storedVersion ->
            if (!futureSchemaSaveBlockedRecorded) {
                futureSchemaSaveBlockedRecorded = true
                CrashDiagnostics.record(
                    "save_blocked_future_schema",
                    "stored=$storedVersion current=$CURRENT_SCHEMA_VERSION"
                )
            }
        }
    }

    suspend fun clearBrowsingData(keepBookmarks: Boolean) {
        // 判断: 将来版データでも削除は許可する。ユーザーが明示的に求めた削除を
        // 止めると、消したい履歴・タブが残り続けてしまうため。
        // ただしschema_versionには触れない。ブックマークや設定など残る将来版
        // データを守るため、save()の読み取り専用は削除後も維持される
        // （新しい版へ戻せば再び保存できるようになる）。
        context.browserDataStore.edit { preferences ->
            preferences.remove(Keys.history)
            preferences.remove(Keys.tabs)
            preferences.remove(Keys.selectedTab)
            // 破損退避にも履歴・タブのURLが残るため、削除時は一緒に消す。
            preferences.remove(stringPreferencesKey("tabs_backup"))
            preferences.remove(stringPreferencesKey("history_backup"))
            if (!keepBookmarks) preferences.remove(stringPreferencesKey("bookmarks_backup"))
            if (!keepBookmarks) preferences.remove(Keys.bookmarks)
        }
    }

    /**
     * JSONとして読めない保存値があれば、空で上書きされる前に原文をバックアップキーへ退避する。
     * 退避済みバックアップは上書きしない（最初の破損原文を残す）。
     */
    private suspend fun backupCorruptValues(preferences: Preferences) {
        val targets: List<kotlin.Pair<Preferences.Key<String>, String>> = listOf(
            kotlin.Pair(Keys.tabs, "tabs_backup"),
            kotlin.Pair(Keys.history, "history_backup"),
            kotlin.Pair(Keys.bookmarks, "bookmarks_backup"),
        )
        val corrupt = targets.filter { (key, _) ->
            val raw = preferences[key]
            !raw.isNullOrBlank() && !StateCodec.isParsableArray(raw)
        }
        if (corrupt.isEmpty()) return
        context.browserDataStore.edit { stored ->
            corrupt.forEach { (key, backupName) ->
                val backupKey = stringPreferencesKey(backupName)
                val raw = preferences[key]
                if (stored[backupKey] == null && raw != null) stored[backupKey] = raw
            }
        }
        CrashDiagnostics.record(
            "persisted_value_corrupt", corrupt.joinToString(",") { it.second }
        )
    }

    private companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

data class BrowserPersistedState(
    val tabs: List<BrowserTab>,
    val selectedTabId: String?,
    val history: List<HistoryEntry>,
    val bookmarks: List<Bookmark>,
    val settings: BrowserSettings
)
