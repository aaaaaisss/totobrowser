package io.github.aaaaaisss.toto.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.aaaaaisss.toto.core.model.Settings
import kotlinx.coroutines.flow.first

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "toto_browser")

/**
 * DataStore Preferences への保存窓口。codecは [StateCodec] に分離してある。
 * 復号に失敗した原文は上書きせず、バックアップキーへ退避してから初期状態を返す。
 */
class BrowserRepository(private val context: Context) {

    sealed interface LoadResult {
        data class Loaded(val state: PersistedState) : LoadResult
        data object Fresh : LoadResult

        /** 破損を検知し、原文をバックアップへ退避した。 */
        data class RecoveredFromCorruption(val reason: String) : LoadResult
    }

    suspend fun load(): LoadResult {
        val prefs = context.dataStore.data.first()
        val raw = prefs[KEY_STATE] ?: return LoadResult.Fresh
        return when (val result = StateCodec.decode(raw)) {
            is StateCodec.DecodeResult.Ok -> LoadResult.Loaded(result.state)
            is StateCodec.DecodeResult.Corrupt -> {
                // 原文を失わないよう、まず退避してから初期状態で始める。
                context.dataStore.edit { it[KEY_STATE_BACKUP] = result.raw }
                LoadResult.RecoveredFromCorruption(result.reason)
            }
        }
    }

    suspend fun save(state: PersistedState) {
        context.dataStore.edit { it[KEY_STATE] = StateCodec.encode(state) }
    }

    companion object {
        private val KEY_STATE = stringPreferencesKey("state_payload")
        private val KEY_STATE_BACKUP = stringPreferencesKey("state_payload_backup")

        fun defaultState(firstTabId: String): PersistedState = PersistedState(
            tabs = listOf(io.github.aaaaaisss.toto.core.model.Tab(id = firstTabId)),
            selectedId = firstTabId,
            settings = Settings(),
        )
    }
}
