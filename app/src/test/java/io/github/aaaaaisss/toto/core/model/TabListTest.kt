package io.github.aaaaaisss.toto.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TabListTest {

    private fun tab(id: String) = Tab(id = id, url = "https://example.com/$id")

    @Test
    fun `add selects the new tab by default`() {
        val list = TabList.of(tab("a")).add(tab("b"))
        assertEquals(listOf("a", "b"), list.tabs.map { it.id })
        assertEquals("b", list.selectedId)
    }

    @Test
    fun `closing selected tab selects right neighbor then left`() {
        var list = TabList.of(tab("a")).add(tab("b")).add(tab("c")).select("b")
        list = list.close("b")
        assertEquals("c", list.selectedId)
        list = list.close("c")
        assertEquals("a", list.selectedId)
    }

    @Test
    fun `closing last tab resets it to home instead of emptying`() {
        val list = TabList.of(tab("a")).close("a")
        assertEquals(1, list.tabs.size)
        assertTrue(list.selected.isHome)
    }

    @Test
    fun `closing unknown id is a no-op`() {
        val list = TabList.of(tab("a"))
        assertEquals(list, list.close("zzz"))
    }

    @Test
    fun `restore falls back when selection is missing or tabs empty`() {
        val restored = TabList.restore(listOf(tab("a"), tab("b")), "missing", tab("f"))
        assertEquals("a", restored.selectedId)
        val empty = TabList.restore(emptyList(), null, tab("f"))
        assertEquals("f", empty.selectedId)
    }

    @Test
    fun `restore drops duplicate ids`() {
        val restored = TabList.restore(listOf(tab("a"), tab("a")), "a", tab("f"))
        assertEquals(1, restored.tabs.size)
    }
}
