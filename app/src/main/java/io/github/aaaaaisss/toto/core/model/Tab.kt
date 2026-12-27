package io.github.aaaaaisss.toto.core.model

/**
 * タブ1枚分の永続化可能な状態。WebViewそのものや進捗などの一時状態は含めない。
 * URLとタイトルの真実はここ（ViewModelが保持する一覧）に置き、
 * WebView側は報告者として更新を通知するだけにする（docs/DESIGN.md 原則1）。
 */
data class Tab(
    val id: String,
    val url: String = HOME_URL,
    val title: String = "",
) {
    val isHome: Boolean get() = url == HOME_URL || url.isBlank()

    companion object {
        const val HOME_URL = "about:blank"
    }
}
