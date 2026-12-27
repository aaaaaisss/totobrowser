package io.github.aaaaaisss.toto.core.model

/**
 * タブ一覧と選択中タブの純粋な状態遷移。
 * ViewModelはこれを保持し、操作はすべてここの関数を通す。
 * 不変条件: tabs は空にならず、selectedId は必ず tabs の中にある。
 */
data class TabList(
    val tabs: List<Tab>,
    val selectedId: String,
) {
    init {
        require(tabs.isNotEmpty()) { "tabs must not be empty" }
        require(tabs.any { it.id == selectedId }) { "selectedId must exist in tabs" }
        require(tabs.distinctBy { it.id }.size == tabs.size) { "tab ids must be unique" }
    }

    val selected: Tab get() = tabs.first { it.id == selectedId }

    fun add(tab: Tab, select: Boolean = true): TabList {
        require(tabs.none { it.id == tab.id }) { "duplicate tab id: ${tab.id}" }
        return copy(
            tabs = tabs + tab,
            selectedId = if (select) tab.id else selectedId,
        )
    }

    fun select(id: String): TabList =
        if (tabs.any { it.id == id }) copy(selectedId = id) else this

    /**
     * タブを閉じる。最後の1枚は閉じずにホームへ戻す（空一覧を作らない）。
     * 選択中を閉じた場合は右隣、なければ左隣を選ぶ。
     */
    fun close(id: String): TabList {
        val index = tabs.indexOfFirst { it.id == id }
        if (index < 0) return this
        if (tabs.size == 1) {
            return copy(tabs = listOf(tabs[0].copy(url = Tab.HOME_URL, title = "")))
        }
        val remaining = tabs.filterNot { it.id == id }
        val nextSelected = when {
            selectedId != id -> selectedId
            index < remaining.size -> remaining[index].id
            else -> remaining.last().id
        }
        return TabList(remaining, nextSelected)
    }

    fun update(id: String, transform: (Tab) -> Tab): TabList =
        copy(tabs = tabs.map { if (it.id == id) transform(it) else it })

    companion object {
        fun of(tab: Tab): TabList = TabList(listOf(tab), tab.id)

        /** 永続化データからの復元用。壊れた組合せは先頭選択に倒す。 */
        fun restore(tabs: List<Tab>, selectedId: String?, fallback: Tab): TabList {
            val unique = tabs.distinctBy { it.id }
            if (unique.isEmpty()) return of(fallback)
            val selected = unique.firstOrNull { it.id == selectedId } ?: unique.first()
            return TabList(unique, selected.id)
        }
    }
}
