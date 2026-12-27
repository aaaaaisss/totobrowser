package io.github.aaaaaisss.toto.core.model

/**
 * ユーザー設定。再生速度の真実もここに1つだけ置く（原則1）。
 * adBlockingEnabled は第2弾の広告層の有効化条件になる。
 * darkMode は WebView の algorithmic darkening に反映する。
 */
data class Settings(
    val adBlockingEnabled: Boolean = true,
    val darkMode: Boolean = false,
    val playbackRate: Float = 1.0f,
    val searchTemplate: String = DEFAULT_SEARCH_TEMPLATE,
) {
    /** 範囲外の値を丸めたコピーを返す。永続化データが壊れていても暴走しないため。 */
    fun normalized(): Settings = copy(
        playbackRate = playbackRate.coerceIn(MIN_PLAYBACK_RATE, MAX_PLAYBACK_RATE),
        searchTemplate = searchTemplate.ifBlank { DEFAULT_SEARCH_TEMPLATE },
    )

    companion object {
        const val DEFAULT_SEARCH_TEMPLATE = "https://www.google.com/search?q=%s"
        const val MIN_PLAYBACK_RATE = 0.25f
        const val MAX_PLAYBACK_RATE = 4.0f

        /** 速度ボタンの循環候補。 */
        val PLAYBACK_RATE_STEPS = listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.5f, 0.75f)

        fun nextPlaybackRate(current: Float): Float {
            val index = PLAYBACK_RATE_STEPS.indexOfFirst { it == current }
            return PLAYBACK_RATE_STEPS[(index + 1) % PLAYBACK_RATE_STEPS.size]
        }
    }
}
