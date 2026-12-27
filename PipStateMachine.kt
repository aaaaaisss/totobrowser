package io.github.aaaaaisss.toto.core.video

/**
 * PiP の状態機械（docs/DESIGN.md 原則2）。
 *
 * 対象videoの同一性とユーザー意図はここが所有する。JSは再生/停止を報告し、
 * ここが出す [Effect] だけを実行する。自動再開は「指定video・意図=再生・
 * PiP中または全画面中」で理由不明の停止が起きた場合に限る。
 * 非アクティブなリール（指定外video）の停止には一切反応しない。
 */
class PipStateMachine {

    enum class Mode { INLINE, FULLSCREEN, PIP }
    enum class Intent { PLAY, PAUSE }

    sealed interface Effect {
        data class PlayVideo(val videoId: String) : Effect
        data class PauseVideo(val videoId: String) : Effect
        data object EnterPip : Effect
        data object ExitPip : Effect
    }

    var mode: Mode = Mode.INLINE
        private set
    var targetVideoId: String? = null
        private set
    var intent: Intent = Intent.PAUSE
        private set

    /** 主videoが変わった（JSの主video判定からの報告）。 */
    fun onPrimaryVideoChanged(videoId: String?, playing: Boolean) {
        if (videoId != targetVideoId) {
            targetVideoId = videoId
            intent = if (playing) Intent.PLAY else Intent.PAUSE
        }
    }

    /** ユーザーが再生/停止を明示した。 */
    fun onUserIntent(intent: Intent): List<Effect> {
        this.intent = intent
        val id = targetVideoId ?: return emptyList()
        return listOf(
            if (intent == Intent.PLAY) Effect.PlayVideo(id) else Effect.PauseVideo(id)
        )
    }

    fun onEnterPipRequested(): List<Effect> {
        if (mode == Mode.PIP || targetVideoId == null) return emptyList()
        mode = Mode.PIP
        return listOf(Effect.EnterPip)
    }

    fun onPipExited(): List<Effect> {
        if (mode != Mode.PIP) return emptyList()
        mode = Mode.INLINE
        return listOf(Effect.ExitPip)
    }

    fun onFullscreenChanged(fullscreen: Boolean) {
        mode = when {
            fullscreen -> Mode.FULLSCREEN
            mode == Mode.FULLSCREEN -> Mode.INLINE
            else -> mode
        }
    }

    /**
     * videoが止まったというJSからの報告。
     * @param userInitiated ユーザー操作・メディアキー等による停止か
     * @return 自動再開すべき場合のみ PlayVideo。指定外video・意図=停止・
     *         インライン表示中は常に空（YouTube側の正当な停止を邪魔しない）。
     */
    fun onVideoPaused(videoId: String, userInitiated: Boolean): List<Effect> {
        if (userInitiated) {
            if (videoId == targetVideoId) intent = Intent.PAUSE
            return emptyList()
        }
        if (videoId != targetVideoId) return emptyList()
        if (intent != Intent.PLAY) return emptyList()
        if (mode == Mode.INLINE) return emptyList()
        return listOf(Effect.PlayVideo(videoId))
    }

    fun onVideoPlaying(videoId: String) {
        if (videoId == targetVideoId) intent = Intent.PLAY
    }
}
