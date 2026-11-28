package com.livesessiongate.content

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

class TtlJitterTest {
    @Test
    fun `지터가 꺼져 있으면 기본 TTL을 그대로 반환한다`() {
        val base = Duration.ofSeconds(10)
        assertThat(TtlJitter.apply(base, 0.3, enabled = false)).isEqualTo(base)
    }

    @Test
    fun `지터가 켜져 있으면 값이 기본 TTL의 비율 범위 안에 있다`() {
        val base = Duration.ofSeconds(10)
        val ratio = 0.3
        val samples = (1..200).map { TtlJitter.apply(base, ratio, true).toMillis() }
        val min = (10_000 - 3_000)
        val max = (10_000 + 3_000)
        assertThat(samples).allMatch { it in min..max }
        assertThat(samples.toSet().size).isGreaterThan(1)
    }
}
