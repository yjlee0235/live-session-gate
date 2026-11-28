package com.livesessiongate.session

import com.livesessiongate.config.AppProperties
import com.livesessiongate.support.RedisInfrastructure
import com.livesessiongate.support.acquireCommand
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class NaiveConcurrentLimitRaceTest {
    private val redisHandle = RedisInfrastructure.handle
    private lateinit var redis: StringRedisTemplate
    private lateinit var limiter: NaiveConcurrentLimitService

    @BeforeEach
    fun setUp() {
        redis = redisHandle.newTemplate()
        redisHandle.flush(redis)
        val props = AppProperties().apply { session.naiveRaceDelay = Duration.ofMillis(40) }
        limiter = NaiveConcurrentLimitService(redis, Clock.systemUTC(), props)
    }

    @Test
    @Timeout(20)
    fun `비원자적 검사는 동시 요청에서 한도를 넘긴다`() {
        val limit = 2
        val threads = 16
        val results = ConcurrentLinkedQueue<AcquireResult>()
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        repeat(threads) { i ->
            pool.submit {
                barrier.await(10, TimeUnit.SECONDS)
                results.add(limiter.acquire(acquireCommand(userId = "naive-user", limit = limit, deviceId = "d-$i")))
            }
        }
        pool.shutdown()
        assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue()
        val granted = results.count { it is AcquireResult.Granted }
        val active = limiter.listActive("naive-user").size
        assertThat(granted).isGreaterThan(limit)
        assertThat(active).isGreaterThan(limit)
    }
}
