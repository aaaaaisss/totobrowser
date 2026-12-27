package io.github.aaaaaisss.toto.core.bridge

/**
 * JSブリッジ通知の過剰呼び出し対策。純粋ロジックとして単体テスト対象にするため、
 * 時刻と遅延実行は呼び出し側から注入する（実機では SystemClock.uptimeMillis と
 * WebView.postDelayed）。
 *
 * 方針は「落とさず、まとめて遅らせる」:
 * - 同一値の重複は [dedupeWindowMs] の間だけ抑制する。無期限に抑制すると、
 *   ネイティブ側の状態が別経路でリセットされた後の再通知（メディア再生状態の
 *   定期再通知など）まで塞いでしまうため、窓を切る。
 * - 最小間隔 [minIntervalMs] 未満の連続通知は最新値だけを保持し、間隔経過後に
 *   届ける（trailing edge）。単に落とすと、JS側の重複抑制と噛み合って
 *   最終値が二度と届かず古い値が残る（スクロール終了時のbounds等）。
 * - 保持中に値が直近の配信値へ戻った場合は、窓内なら配信自体を省略する
 *   （再生→一時停止→再生の短時間往復で状態表示をちらつかせない）。
 *
 * ブリッジはJSスレッドから呼ばれるが、遅延実行はUIスレッドで走るため
 * 内部状態は同期し、配信コールバックはロック外で呼ぶ。
 */
class BridgeRateLimiter<T>(
    private val minIntervalMs: Long,
    private val dedupeWindowMs: Long = Long.MAX_VALUE,
    private val clock: () -> Long,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit,
    private val deliver: (T) -> Unit,
) {
    private var hasDelivered = false
    private var lastDelivered: T? = null
    private var lastDeliveredAtMs = 0L
    private var hasPending = false
    private var pending: T? = null
    private var scheduled = false

    fun offer(value: T) {
        var toDeliver: T? = null
        synchronized(this) {
            val now = clock()
            // 保持中の値が無い同一値の再通知は、窓内なら何もしない。
            // （保持中がある場合は「戻った」可能性があるため下の経路で処理する）
            if (!hasPending && isDuplicateLocked(value, now)) return
            pending = value
            hasPending = true
            if (scheduled) return
            val waitMs = if (hasDelivered) {
                minIntervalMs - (now - lastDeliveredAtMs).coerceAtLeast(0L)
            } else {
                0L
            }
            if (waitMs > 0L) {
                scheduled = true
                schedule(waitMs) { onTimer() }
                return
            }
            toDeliver = takePendingLocked(now)
        }
        toDeliver?.let(deliver)
    }

    private fun onTimer() {
        val toDeliver: T?
        synchronized(this) {
            scheduled = false
            toDeliver = takePendingLocked(clock())
        }
        toDeliver?.let(deliver)
    }

    /** 保持中の最新値を取り出す。直近配信値への復帰（窓内）なら配信を省略する。 */
    private fun takePendingLocked(now: Long): T? {
        if (!hasPending) return null
        val value = pending
        pending = null
        hasPending = false
        if (value != null && isDuplicateLocked(value, now)) return null
        @Suppress("UNCHECKED_CAST")
        val result = value as T
        hasDelivered = true
        lastDelivered = result
        lastDeliveredAtMs = now
        return result
    }

    private fun isDuplicateLocked(value: T, now: Long): Boolean =
        hasDelivered && value == lastDelivered && now - lastDeliveredAtMs < dedupeWindowMs
}
