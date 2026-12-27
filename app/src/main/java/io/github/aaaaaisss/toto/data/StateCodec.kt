package io.github.aaaaaisss.toto.data

import io.github.aaaaaisss.toto.core.model.Settings
import io.github.aaaaaisss.toto.core.model.Tab
import java.net.URLDecoder
import java.net.URLEncoder

/** 永続化する状態の全体像。 */
data class PersistedState(
    val tabs: List<Tab>,
    val selectedId: String?,
    val settings: Settings,
)

/**
 * タブ＋設定 <-> 文字列 の純粋codec（Android非依存・単体テスト対象）。
 *
 * 形式は行指向で、先頭にスキーマ版を持つ:
 * ```
 * toto-state v=1
 * selected=<tabId>
 * settings adBlocking=1 darkMode=0 playbackRate=1.0 searchTemplate=<url-encoded>
 * tab <id>\t<url-encoded url>\t<url-encoded title>
 * ```
 * 復号に失敗したら例外で潰さず [DecodeResult.Corrupt] を返し、
 * 呼び出し側（Repository）が原文をバックアップキーへ退避できるようにする。
 * 旧ねこぶらうざは復号失敗でタブ・履歴が静かに空になっていた。その反省。
 */
object StateCodec {

    const val SCHEMA_VERSION = 1
    private const val HEADER = "toto-state"

    sealed interface DecodeResult {
        data class Ok(val state: PersistedState) : DecodeResult
        data class Corrupt(val raw: String, val reason: String) : DecodeResult
    }

    fun encode(state: PersistedState): String {
        val s = state.settings.normalized()
        val lines = mutableListOf<String>()
        lines += "$HEADER v=$SCHEMA_VERSION"
        lines += "selected=${state.selectedId ?: ""}"
        lines += "settings adBlocking=${if (s.adBlockingEnabled) 1 else 0}" +
            " darkMode=${if (s.darkMode) 1 else 0}" +
            " playbackRate=${s.playbackRate}" +
            " searchTemplate=${enc(s.searchTemplate)}"
        for (tab in state.tabs) {
            lines += "tab ${tab.id}\t${enc(tab.url)}\t${enc(tab.title)}"
        }
        return lines.joinToString("\n")
    }

    fun decode(raw: String): DecodeResult {
        if (raw.isBlank()) return DecodeResult.Corrupt(raw, "empty payload")
        return try {
            val lines = raw.lines().filter { it.isNotEmpty() }
            val header = lines.firstOrNull() ?: return DecodeResult.Corrupt(raw, "missing header")
            val version = header.removePrefix("$HEADER v=").toIntOrNull()
            if (!header.startsWith("$HEADER v=") || version == null) {
                return DecodeResult.Corrupt(raw, "bad header: $header")
            }
            if (version != SCHEMA_VERSION) {
                return DecodeResult.Corrupt(raw, "unsupported schema version: $version")
            }
            var selectedId: String? = null
            var settings = Settings()
            val tabs = mutableListOf<Tab>()
            for (line in lines.drop(1)) {
                when {
                    line.startsWith("selected=") ->
                        selectedId = line.removePrefix("selected=").ifBlank { null }
                    line.startsWith("settings ") -> settings = parseSettings(line)
                    line.startsWith("tab ") -> tabs += parseTab(line)
                    else -> return DecodeResult.Corrupt(raw, "unknown line: $line")
                }
            }
            DecodeResult.Ok(PersistedState(tabs, selectedId, settings.normalized()))
        } catch (e: Exception) {
            DecodeResult.Corrupt(raw, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun parseSettings(line: String): Settings {
        val fields = line.removePrefix("settings ").split(' ')
            .mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i) to part.substring(i + 1)
            }.toMap()
        return Settings(
            adBlockingEnabled = fields["adBlocking"] != "0",
            darkMode = fields["darkMode"] == "1",
            playbackRate = fields["playbackRate"]?.toFloatOrNull() ?: 1.0f,
            searchTemplate = fields["searchTemplate"]?.let(::dec) ?: Settings.DEFAULT_SEARCH_TEMPLATE,
        )
    }

    private fun parseTab(line: String): Tab {
        val parts = line.removePrefix("tab ").split('\t')
        require(parts.size == 3 && parts[0].isNotBlank()) { "bad tab line" }
        return Tab(id = parts[0], url = dec(parts[1]), title = dec(parts[2]))
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
    private fun dec(value: String): String = URLDecoder.decode(value, "UTF-8")
}
