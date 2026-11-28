package com.livesessiongate.content

import java.time.Duration
import java.util.concurrent.ThreadLocalRandom

object TtlJitter {
    /**
     * 고정 TTL을 쓰면 같은 시각에 적재된 핫키가 한꺼번에 만료된다.
     * ±ratio 범위로 만료를 흩뿌려 스탬피드를 줄인다.
     */
    fun apply(base: Duration, ratio: Double, enabled: Boolean): Duration {
        if (!enabled || ratio <= 0.0) {
            return base
        }
        val baseMs = base.toMillis().coerceAtLeast(1)
        val window = (baseMs * ratio).toLong().coerceAtLeast(1)
        val delta = ThreadLocalRandom.current().nextLong(-window, window + 1)
        return Duration.ofMillis((baseMs + delta).coerceAtLeast(50))
    }
}
