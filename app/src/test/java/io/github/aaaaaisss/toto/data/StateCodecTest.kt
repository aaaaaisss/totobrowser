package io.github.aaaaaisss.toto.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * StateCodecの往復・破損耐性・旧形式（org.json出力）互換のテスト。
 * 旧形式サンプルは従来のBrowserRepositoryがorg.jsonで書いていた文字列そのもの。
 */
class StateCodecTest {

    // ---- 往復 ----

    @Test
    fun tabsRoundTrip() {
        val tabs = listOf(
            BrowserTab(
                id = "tab-1",
                url = "https://example.com/path?q=1",
                title = "例",
                displayText = "https://example.com/path?q=1",
                displayMode = AddressDisplayMode.URL,
                lastRequestedUrl = "https://example.com/path?q=1",
                isHome = false,
                isPrivate = false,
            ),
            BrowserTab(
                id = "tab-2",
                url = "https://www.google.com/search?q=ねこ",
                title = "ねこ - Google 検索",
                displayText = "ねこ",
                displayMode = AddressDisplayMode.SEARCH,
                lastRequestedUrl = "https://www.google.com/search?q=ねこ",
                isHome = false,
                isPrivate = true,
            ),
            BrowserTab(id = "tab-3", url = "", title = "ホーム", isHome = true),
        )
        val decoded = StateCodec.decodeTabs(StateCodec.encodeTabs(tabs))
        // canGoBack/canGoForwardは保存対象外で常にfalse。それ以外は一致する。
        assertEquals(tabs, decoded)
    }

    @Test
    fun historyRoundTripWithAndWithoutQuery() {
        val history = listOf(
            HistoryEntry(id = "h1", title = "検索", url = "https://www.google.com/search?q=a", query = "a", visitedAt = 1_700_000_000_000L),
            HistoryEntry(id = "h2", title = "通常", url = "https://example.com/", query = null, visitedAt = 1_700_000_100_000L),
        )
        val encoded = StateCodec.encodeHistory(history)
        // queryがnullの項目はキー自体を書かない（旧org.json出力との互換）。
        assertFalse(encoded.contains("\"query\":null"))
        assertEquals(history, StateCodec.decodeHistory(encoded))
    }

    @Test
    fun bookmarksRoundTrip() {
        val bookmarks = listOf(
            Bookmark(id = "b1", title = "例", url = "https://example.com/", createdAt = 1_600_000_000_000L),
        )
        assertEquals(bookmarks, StateCodec.decodeBookmarks(StateCodec.encodeBookmarks(bookmarks)))
    }

    @Test
    fun stringListRoundTripNormalizes() {
        val encoded = StateCodec.encodeStringList(listOf(" Example.COM ", "example.com", "", "  ", "Sub.Example.jp"))
        assertEquals(listOf("example.com", "sub.example.jp"), StateCodec.decodeStringList(encoded))
    }

    @Test
    fun emptyListsRoundTrip() {
        assertEquals("[]", StateCodec.encodeTabs(emptyList()))
        assertTrue(StateCodec.decodeTabs("[]").isEmpty())
        assertTrue(StateCodec.decodeHistory(null).isEmpty())
        assertTrue(StateCodec.decodeBookmarks("").isEmpty())
        assertTrue(StateCodec.decodeStringList(null).isEmpty())
    }

    // ---- エスケープ ----

    @Test
    fun escapesRoundTrip() {
        val tricky = "引用符\" バックスラッシュ\\ 改行\n タブ\t 復帰\r 制御\u0001 絵文字🐱 スラッシュ/"
        val bookmarks = listOf(Bookmark(id = "b", title = tricky, url = "https://example.com/", createdAt = 1L))
        val encoded = StateCodec.encodeBookmarks(bookmarks)
        // 生の改行・制御文字がJSON文字列内に残っていないこと。
        assertFalse(encoded.contains('\n'))
        assertTrue(encoded.contains("\\\""))
        assertTrue(encoded.contains("\\\\"))
        assertTrue(encoded.contains("\\n"))
        assertEquals(bookmarks, StateCodec.decodeBookmarks(encoded))
    }

    @Test
    fun unicodeEscapesDecode() {
        // org.jsonや他実装が書いた\uエスケープ（サロゲートペア含む）も読める。
        val raw = """[{"id":"b1","title":"ねこ🐱","url":"https://example.com\/","createdAt":5}]"""
        val decoded = StateCodec.decodeBookmarks(raw)
        assertEquals("ねこ🐱", decoded.single().title)
        assertEquals(5L, decoded.single().createdAt)
    }

    // ---- 旧形式サンプル（org.json出力） ----

    @Test
    fun legacyTabsSampleDecodes() {
        // 従来のencodeTabs（org.json）が書いた形式。キー順はorg.jsonの内部順序に依存するため
        // 順序が違っても読めることも含めて確認する。
        val raw = """[{"isPrivate":false,"isHome":false,"lastRequestedUrl":"https://example.com/","displayMode":"URL","displayText":"https://example.com/","title":"Example","url":"https://example.com/","id":"legacy-1"},{"id":"legacy-2","url":"","title":"ホーム","displayText":"","displayMode":"URL","lastRequestedUrl":"","isHome":true,"isPrivate":false}]"""
        val tabs = StateCodec.decodeTabs(raw)
        assertEquals(2, tabs.size)
        assertEquals("legacy-1", tabs[0].id)
        assertEquals("https://example.com/", tabs[0].url)
        assertFalse(tabs[0].isHome)
        assertTrue(tabs[1].isHome)
        assertFalse(tabs[0].canGoBack)
        assertFalse(tabs[0].canGoForward)
    }

    @Test
    fun legacyHistorySampleDecodes() {
        // queryなし項目はキー自体が無いのが旧形式。
        val raw = """[{"id":"h1","title":"ねこ - Google 検索","url":"https://www.google.com/search?q=ねこ","query":"ねこ","visitedAt":1700000000000},{"id":"h2","title":"Example","url":"https://example.com/","visitedAt":1699999999999}]"""
        val history = StateCodec.decodeHistory(raw)
        assertEquals("ねこ", history[0].query)
        assertEquals(1_700_000_000_000L, history[0].visitedAt)
        assertNull(history[1].query)
    }

    @Test
    fun legacyStringListSampleDecodes() {
        assertEquals(
            listOf("example.com", "sub.example.jp"),
            StateCodec.decodeStringList("""["example.com","sub.example.jp"]"""),
        )
    }

    // ---- 破損耐性 ----

    @Test
    fun corruptItemsAreSkippedNotWholeList() {
        val raw = """[{"id":"ok-1","title":"A","url":"https://a.example/","createdAt":1},"文字列項目",42,null,["配列"],{"id":"ok-2","title":"B","url":"https://b.example/","createdAt":2}]"""
        val bookmarks = StateCodec.decodeBookmarks(raw)
        assertEquals(listOf("ok-1", "ok-2"), bookmarks.map { it.id })
    }

    @Test
    fun whollyCorruptValueDecodesToEmpty() {
        assertTrue(StateCodec.decodeTabs("{壊れている").isEmpty())
        assertTrue(StateCodec.decodeTabs("""{"id":"配列でない"}""").isEmpty())
        assertTrue(StateCodec.decodeHistory("123").isEmpty())
        assertTrue(StateCodec.decodeStringList("[\"a\",").isEmpty())
        assertFalse(StateCodec.isParsableArray("{壊れている"))
        assertFalse(StateCodec.isParsableArray("""{"id":1}"""))
        assertTrue(StateCodec.isParsableArray("[]"))
        assertTrue(StateCodec.isParsableArray(""" [ {"id":"x"} ] """))
    }

    @Test
    fun missingFieldsFallBackToDefaults() {
        var counter = 0
        val tabs = StateCodec.decodeTabs("[{}]", newId = { "generated-${counter++}" })
        val tab = tabs.single()
        assertEquals("generated-0", tab.id)
        assertEquals("https://www.google.com/", tab.url)
        assertEquals("新しいタブ", tab.title)
        assertEquals(AddressDisplayMode.URL, tab.displayMode)
        // urlキーが無ければisHome既定はtrue（旧実装のoptBoolean既定に合わせる）。
        assertTrue(tab.isHome)
        assertFalse(tab.isPrivate)

        val history = StateCodec.decodeHistory("[{}]", newId = { "h" }, nowMillis = { 42L })
        assertEquals(42L, history.single().visitedAt)
        assertNull(history.single().query)
    }

    @Test
    fun wrongTypedFieldsAreCoercedLikeOrgJson() {
        // org.jsonのopt*は型が違っても文字列化・解釈を試みる。その挙動に寄せる。
        val raw = """[{"id":123,"title":true,"url":"https://example.com/","displayMode":"UNKNOWN","lastRequestedUrl":null,"isHome":"false","isPrivate":"true"}]"""
        val tab = StateCodec.decodeTabs(raw).single()
        assertEquals("123", tab.id)
        assertEquals("true", tab.title)
        assertEquals(AddressDisplayMode.URL, tab.displayMode)
        // nullは欠落扱いで、urlへのフォールバックになる。
        assertEquals("https://example.com/", tab.lastRequestedUrl)
        assertFalse(tab.isHome)
        assertTrue(tab.isPrivate)

        val history = StateCodec.decodeHistory(
            """[{"id":"h","title":"t","url":"https://example.com/","visitedAt":"1700000000000"}]"""
        )
        assertEquals(1_700_000_000_000L, history.single().visitedAt)
    }

    @Test
    fun deeplyNestedCorruptValueDoesNotCrash() {
        val raw = "[".repeat(10_000)
        assertTrue(StateCodec.decodeTabs(raw).isEmpty())
        assertFalse(StateCodec.isParsableArray(raw))
    }
}
