package io.github.aaaaaisss.toto.data

import java.util.UUID

/**
 * タブ/履歴/ブックマーク/文字列リストの保存形式（JSON配列文字列）のencode/decode。
 *
 * org.json・Androidに依存しない純粋Kotlinとして切り出し、JVM単体テストで
 * 往復・破損耐性・旧形式互換を担保できるようにしたもの。
 * 保存形式は従来のorg.json出力と互換を維持する:
 * - トップレベルはJSON配列、キー名・値の型は変更しない。
 * - HistoryEntry.queryがnullの場合はキー自体を書かない
 *   （org.jsonのJSONObject.put(name, null)がキーを削除する挙動に合わせる）。
 * - decode時の既定値・型変換はorg.jsonのoptString/optBoolean/optLongの
 *   挙動に寄せる（数値・真偽値は文字列化、文字列"true"は真偽値化など）。
 *
 * 読み取りは書き込みより寛容にするが、org.json特有の緩い構文
 * （単引用符・引用符なしキー等）は受け付けない。そのような値は
 * 破損として扱われ、呼び出し側で原文がバックアップ退避される。
 * org.jsonで書かれた正規の旧データは厳密なJSONなので影響を受けない。
 */
object StateCodec {

    // ---- タブ ----

    fun encodeTabs(tabs: List<BrowserTab>): String = writeJson(JsonArray(tabs.map { tab ->
        JsonObject(linkedMapOf(
            "id" to JsonString(tab.id),
            "url" to JsonString(tab.url),
            "title" to JsonString(tab.title),
            "displayText" to JsonString(tab.displayText),
            "displayMode" to JsonString(tab.displayMode.name),
            // BackForwardListはWebViewインスタンス内だけの状態であり、DataStoreへ保存しない。
            // 次回生成時はfalseから開始し、onHistoryStateで実体に合わせて更新する。
            "lastRequestedUrl" to JsonString(tab.lastRequestedUrl),
            "isHome" to JsonBoolean(tab.isHome),
            "isPrivate" to JsonBoolean(tab.isPrivate),
        ))
    }))

    fun decodeTabs(
        raw: String?,
        newId: () -> String = { UUID.randomUUID().toString() },
    ): List<BrowserTab> = decodeArray(raw) { item ->
        BrowserTab(
            id = item.stringOr("id", newId()),
            url = item.stringOr("url", "https://www.google.com/"),
            title = item.stringOr("title", "新しいタブ"),
            displayText = item.stringOr("displayText", ""),
            displayMode = runCatching { AddressDisplayMode.valueOf(item.stringOr("displayMode", "")) }
                .getOrDefault(AddressDisplayMode.URL),
            lastRequestedUrl = item.stringOr("lastRequestedUrl", item.stringOr("url", "")),
            // WebViewのBackForwardListそのものは保存していないため、以前の真偽値を復元すると
            // 「有効に見えるが戻れない」操作になってしまう。再生成後のWebViewが実測で更新するまでOFFにする。
            canGoBack = false,
            canGoForward = false,
            isHome = item.booleanOr("isHome", item.stringOr("url", "").isBlank()),
            isPrivate = item.booleanOr("isPrivate", false),
        )
    }

    // ---- 履歴 ----

    fun encodeHistory(history: List<HistoryEntry>): String = writeJson(JsonArray(history.map { entry ->
        val fields = linkedMapOf<String, JsonValue>(
            "id" to JsonString(entry.id),
            "title" to JsonString(entry.title),
            "url" to JsonString(entry.url),
        )
        // queryがnullならキー自体を書かない（旧org.json出力との互換）。
        entry.query?.let { fields["query"] = JsonString(it) }
        fields["visitedAt"] = JsonNumber(entry.visitedAt.toString())
        JsonObject(fields)
    }))

    fun decodeHistory(
        raw: String?,
        newId: () -> String = { UUID.randomUUID().toString() },
        nowMillis: () -> Long = System::currentTimeMillis,
    ): List<HistoryEntry> = decodeArray(raw) { item ->
        HistoryEntry(
            id = item.stringOr("id", newId()),
            title = item.stringOr("title", ""),
            url = item.stringOr("url", ""),
            query = item.stringOr("query", "").ifBlank { null },
            visitedAt = item.longOr("visitedAt", nowMillis()),
        )
    }

    // ---- ブックマーク ----

    fun encodeBookmarks(bookmarks: List<Bookmark>): String = writeJson(JsonArray(bookmarks.map { bookmark ->
        JsonObject(linkedMapOf(
            "id" to JsonString(bookmark.id),
            "title" to JsonString(bookmark.title),
            "url" to JsonString(bookmark.url),
            "createdAt" to JsonNumber(bookmark.createdAt.toString()),
        ))
    }))

    fun decodeBookmarks(
        raw: String?,
        newId: () -> String = { UUID.randomUUID().toString() },
        nowMillis: () -> Long = System::currentTimeMillis,
    ): List<Bookmark> = decodeArray(raw) { item ->
        Bookmark(
            id = item.stringOr("id", newId()),
            title = item.stringOr("title", ""),
            url = item.stringOr("url", ""),
            createdAt = item.longOr("createdAt", nowMillis()),
        )
    }

    // ---- 文字列リスト（除外ホスト等） ----

    fun encodeStringList(values: List<String>): String = writeJson(
        JsonArray(normalizeStringList(values).map(::JsonString))
    )

    fun decodeStringList(raw: String?): List<String> {
        val array = parseArrayOrNull(raw) ?: return emptyList()
        // 旧実装はoptStringで数値・真偽値も文字列化していた。オブジェクト/配列は
        // 文字列化してもホスト名として無意味なため、項目単位で読み飛ばす。
        val values = array.items.mapNotNull { item ->
            when (item) {
                is JsonString -> item.value
                is JsonNumber -> item.raw
                is JsonBoolean -> item.value.toString()
                else -> null
            }
        }
        return normalizeStringList(values)
    }

    private fun normalizeStringList(values: List<String>): List<String> =
        values.map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct()

    /** 保存値がJSON配列として読めるか。破損値バックアップ要否の判定に使う。 */
    fun isParsableArray(raw: String): Boolean = parseArrayOrNull(raw) != null

    // ---- 共通decode ----

    private fun <T> decodeArray(raw: String?, map: (JsonObject) -> T): List<T> {
        val array = parseArrayOrNull(raw) ?: return emptyList()
        // 1項目の破損で全体を空にしない。読める項目だけ復元する。
        return array.items.mapNotNull { item ->
            (item as? JsonObject)?.let { runCatching { map(it) }.getOrNull() }
        }
    }

    private fun parseArrayOrNull(raw: String?): JsonArray? {
        if (raw.isNullOrBlank()) return null
        return runCatching { JsonParser(raw).parse() }.getOrNull() as? JsonArray
    }
}

// ---- 最小JSONモデル ----

private sealed interface JsonValue

private data class JsonObject(val fields: Map<String, JsonValue>) : JsonValue {
    /** org.jsonのoptString(name, fallback)相当。null・欠落はfallback、数値・真偽値は文字列化。 */
    fun stringOr(name: String, fallback: String): String = when (val value = fields[name]) {
        is JsonString -> value.value
        is JsonNumber -> value.raw
        is JsonBoolean -> value.value.toString()
        else -> fallback
    }

    /** org.jsonのoptBoolean(name, fallback)相当。文字列"true"/"false"も解釈する。 */
    fun booleanOr(name: String, fallback: Boolean): Boolean = when (val value = fields[name]) {
        is JsonBoolean -> value.value
        is JsonString -> when {
            value.value.equals("true", ignoreCase = true) -> true
            value.value.equals("false", ignoreCase = true) -> false
            else -> fallback
        }
        else -> fallback
    }

    /** org.jsonのoptLong(name, fallback)相当。数値文字列も解釈する。 */
    fun longOr(name: String, fallback: Long): Long = when (val value = fields[name]) {
        is JsonNumber -> value.raw.toLongOrNull()
            ?: value.raw.toDoubleOrNull()?.toLong()
            ?: fallback
        is JsonString -> value.value.toLongOrNull()
            ?: value.value.toDoubleOrNull()?.toLong()
            ?: fallback
        else -> fallback
    }
}

private data class JsonArray(val items: List<JsonValue>) : JsonValue
private data class JsonString(val value: String) : JsonValue
private data class JsonNumber(val raw: String) : JsonValue
private data class JsonBoolean(val value: Boolean) : JsonValue
private data object JsonNull : JsonValue

// ---- JSON書き出し ----

private fun writeJson(value: JsonValue): String = buildString { appendJson(value) }

private fun StringBuilder.appendJson(value: JsonValue) {
    when (value) {
        is JsonObject -> {
            append('{')
            value.fields.entries.forEachIndexed { index, (key, fieldValue) ->
                if (index > 0) append(',')
                appendJsonString(key)
                append(':')
                appendJson(fieldValue)
            }
            append('}')
        }
        is JsonArray -> {
            append('[')
            value.items.forEachIndexed { index, item ->
                if (index > 0) append(',')
                appendJson(item)
            }
            append(']')
        }
        is JsonString -> appendJsonString(value.value)
        is JsonNumber -> append(value.raw)
        is JsonBoolean -> append(value.value.toString())
        JsonNull -> append("null")
    }
}

private fun StringBuilder.appendJsonString(text: String) {
    append('"')
    for (char in text) {
        when (char) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (char < ' ') {
                append("\\u")
                append(char.code.toString(16).padStart(4, '0'))
            } else {
                append(char)
            }
        }
    }
    append('"')
}

// ---- JSON読み取り（再帰下降、深さ制限付き） ----

private class JsonParseException(message: String) : Exception(message)

private class JsonParser(private val text: String) {
    private var pos = 0

    fun parse(): JsonValue {
        skipWhitespace()
        val value = parseValue(depth = 0)
        skipWhitespace()
        if (pos != text.length) fail("末尾に余分な文字があります")
        return value
    }

    private fun parseValue(depth: Int): JsonValue {
        if (depth > MAX_DEPTH) fail("ネストが深すぎます")
        if (pos >= text.length) fail("値がありません")
        return when (text[pos]) {
            '{' -> parseObject(depth)
            '[' -> parseArray(depth)
            '"' -> JsonString(parseString())
            't' -> parseLiteral("true", JsonBoolean(true))
            'f' -> parseLiteral("false", JsonBoolean(false))
            'n' -> parseLiteral("null", JsonNull)
            else -> parseNumber()
        }
    }

    private fun parseObject(depth: Int): JsonObject {
        expect('{')
        val fields = linkedMapOf<String, JsonValue>()
        skipWhitespace()
        if (consume('}')) return JsonObject(fields)
        while (true) {
            skipWhitespace()
            if (pos >= text.length || text[pos] != '"') fail("オブジェクトのキーが文字列ではありません")
            val key = parseString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            fields[key] = parseValue(depth + 1)
            skipWhitespace()
            if (consume('}')) return JsonObject(fields)
            expect(',')
        }
    }

    private fun parseArray(depth: Int): JsonArray {
        expect('[')
        val items = mutableListOf<JsonValue>()
        skipWhitespace()
        if (consume(']')) return JsonArray(items)
        while (true) {
            skipWhitespace()
            items += parseValue(depth + 1)
            skipWhitespace()
            if (consume(']')) return JsonArray(items)
            expect(',')
        }
    }

    private fun parseString(): String {
        expect('"')
        val builder = StringBuilder()
        while (true) {
            if (pos >= text.length) fail("文字列が閉じていません")
            when (val char = text[pos++]) {
                '"' -> return builder.toString()
                '\\' -> builder.append(parseEscape())
                // 生の制御文字は厳密なJSONでは不正だが、読み取り側では寛容に受ける。
                else -> builder.append(char)
            }
        }
    }

    private fun parseEscape(): Char {
        if (pos >= text.length) fail("エスケープが途中で終わっています")
        return when (val escaped = text[pos++]) {
            '"' -> '"'
            '\\' -> '\\'
            '/' -> '/'
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> {
                if (pos + 4 > text.length) fail("\\uエスケープが短すぎます")
                val hex = text.substring(pos, pos + 4)
                pos += 4
                // サロゲートペアは2つの\uが連続すればKotlin文字列として自然に結合する。
                hex.toIntOrNull(16)?.toChar() ?: fail("\\uエスケープが不正です")
            }
            else -> fail("不正なエスケープです: \\$escaped")
        }
    }

    private fun parseLiteral(literal: String, value: JsonValue): JsonValue {
        if (!text.startsWith(literal, pos)) fail("リテラルが不正です")
        pos += literal.length
        return value
    }

    private fun parseNumber(): JsonNumber {
        val start = pos
        while (pos < text.length && text[pos] in "-+0123456789.eE") pos++
        if (start == pos) fail("値として解釈できません")
        val raw = text.substring(start, pos)
        // 数字らしくない並び（"1..2"等）は破損として弾く。
        if (raw.toDoubleOrNull() == null) fail("数値が不正です: $raw")
        return JsonNumber(raw)
    }

    private fun skipWhitespace() {
        while (pos < text.length && text[pos] in " \t\n\r") pos++
    }

    private fun consume(char: Char): Boolean {
        if (pos < text.length && text[pos] == char) {
            pos++
            return true
        }
        return false
    }

    private fun expect(char: Char) {
        if (!consume(char)) fail("'$char' が必要です")
    }

    private fun fail(message: String): Nothing =
        throw JsonParseException("$message (位置=$pos)")

    private companion object {
        const val MAX_DEPTH = 100
    }
}
