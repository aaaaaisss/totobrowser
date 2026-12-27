package io.github.aaaaaisss.toto.core.bridge

import org.junit.Assert.assertEquals
import org.junit.Test

class BridgeRateLimiterTest {

    /** 偽時計と手動タイマー。advance で期限の来たタスクを実行する。 */
    private class Harness(
        minIntervalMs: Long,
        dedupeWindowMs: Long = Long.MAX_VALUE,
    ) {
        var now = 0L
        val delivered = mutableListOf<String>()
        private val timers = mutableListOf<Pair<Long, () -> Unit>>()

        val limiter = BridgeRateLimiter<String>(
            minIntervalMs = minIntervalMs,
            dedupeWindowMs = dedupeWindowMs,
            clock = { now },
            schedule = { delayMs, task -> timers += (now + delayMs) to task },
            deliver = { delivered += it },
        )

        fun advanceTo(timeMs: Long) {
            // 実タイマー同様、期限時刻に時計を合わせてから実行する。
            while (true) {
                val due = timers.filter { it.first <= timeMs }.minByOrNull { it.first } ?: break
                timers.remove(due)
                now = due.first
                due.second()
            }
            now = timeMs
        }
    }

    @Test
    fun `first value is delivered immediately`() {
        val h = Harness(minIntervalMs = 100)
        h.limiter.offer("a")
        assertEquals(listOf("a"), h.delivered)
    }

    @Test
    fun `same value is deduplicated`() {
        val h = Harness(minIntervalMs = 100)
        h.limiter.offer("a")
        h.advanceTo(10_000)
        h.limiter.offer("a")
        assertEquals(listOf("a"), h.delivered)
    }

    @Test
    fun `burst is coalesced to latest value after interval`() {
        val h = Harness(minIntervalMs = 100)
        h.limiter.offer("a")
        h.advanceTo(10); h.limiter.offer("b")
        h.advanceTo(20); h.limiter.offer("c")
        h.advanceTo(50); h.limiter.offer("d")
        // 間隔内はまだ届かない（中間値は捨てて最新だけ保持）
        assertEquals(listOf("a"), h.delivered)
        h.advanceTo(100)
        assertEquals(listOf("a", "d"), h.delivered)
    }

    @Test
    fun `final value after burst is not lost`() {
        // スクロール終了時のbounds相当: 最後の値が間隔内でも必ず届く。
        val h = Harness(minIntervalMs = 50)
        h.limiter.offer("0")
        h.advanceTo(60); h.limiter.offer("10")
        h.advanceTo(70); h.limiter.offer("20")
        h.advanceTo(1_000)
        assertEquals(listOf("0", "10", "20"), h.delivered)
    }

    @Test
    fun `value reverting to delivered within interval is not redelivered`() {
        // 再生→一時停止→再生の短時間往復で状態表示をちらつかせない。
        val h = Harness(minIntervalMs = 200, dedupeWindowMs = 1_000)
        h.limiter.offer("play")
        h.advanceTo(50); h.limiter.offer("pause")
        h.advanceTo(100); h.limiter.offer("play")
        h.advanceTo(1_000)
        assertEquals(listOf("play"), h.delivered)
    }

    @Test
    fun `different value after interval is delivered immediately`() {
        val h = Harness(minIntervalMs = 200, dedupeWindowMs = 1_000)
        h.limiter.offer("play")
        h.advanceTo(250); h.limiter.offer("pause")
        assertEquals(listOf("play", "pause"), h.delivered)
    }

    @Test
    fun `same value is redelivered after dedupe window`() {
        // メディア再生状態の定期再通知（2秒間隔）を塞がないための窓。
        val h = Harness(minIntervalMs = 200, dedupeWindowMs = 1_000)
        h.limiter.offer("play")
        h.advanceTo(500); h.limiter.offer("play")
        assertEquals(listOf("play"), h.delivered)
        h.advanceTo(2_000); h.limiter.offer("play")
        assertEquals(listOf("play", "play"), h.delivered)
    }

    @Test
    fun `alternating flood is capped and ends with latest state`() {
        val h = Harness(minIntervalMs = 200, dedupeWindowMs = 1_000)
        // 10ms間隔で play/pause を交互に連打し、最後は pause で止める。
        for (i in 0..19) {
            h.advanceTo(i * 10L)
            h.limiter.offer(if (i % 2 == 0) "play" else "pause")
        }
        h.advanceTo(10_000)
        // 200ms間隔に制限され、最終状態 pause が最後に届く。
        assertEquals("pause", h.delivered.last())
        assertEquals(true, h.delivered.size <= 3)
    }

    @Test
    fun `identical flood is capped to dedupe window`() {
        // PiP要求相当: 同一値の連打は窓内では1回だけ。
        val h = Harness(minIntervalMs = 1_000, dedupeWindowMs = 1_000)
        repeat(100) { i ->
            h.advanceTo(i * 5L)
            h.limiter.offer("pip")
        }
        h.advanceTo(10_000)
        assertEquals(listOf("pip"), h.delivered)
    }
}
