package com.livesessiongate.session

import com.livesessiongate.support.RedisInfrastructure
import com.livesessiongate.support.acquireCommand
import com.livesessiongate.support.newLuaService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LuaConcurrentLimitServiceTest {
    private val redisHandle = RedisInfrastructure.handle
    private lateinit var redis: StringRedisTemplate
    private lateinit var limiter: LuaConcurrentLimitService

    @BeforeEach
    fun setUp() {
        redis = redisHandle.newTemplate()
        redisHandle.flush(redis)
        limiter = newLuaService(redis)
    }

    @Test
    fun `한도 이하면 발급하고 한도에 도달하면 거절한다`() {
        val first = limiter.acquire(acquireCommand(limit = 2, deviceId = "d1"))
        val second = limiter.acquire(acquireCommand(limit = 2, deviceId = "d2"))
        val third = limiter.acquire(acquireCommand(limit = 2, deviceId = "d3"))
        assertThat(first).isInstanceOf(AcquireResult.Granted::class.java)
        assertThat(second).isInstanceOf(AcquireResult.Granted::class.java)
        assertThat(third).isInstanceOf(AcquireResult.Denied::class.java)
        assertThat(limiter.listActive("user-limit-2")).hasSize(2)
    }

    @Test
    fun `같은 deviceId 는 슬롯을 추가로 쓰지 않고 재사용한다`() {
        val first = limiter.acquire(acquireCommand(limit = 1, deviceId = "phone")) as AcquireResult.Granted
        val second = limiter.acquire(acquireCommand(limit = 1, deviceId = "phone"))
        assertThat(second).isInstanceOf(AcquireResult.Reused::class.java)
        assertThat((second as AcquireResult.Reused).session.sessionId).isEqualTo(first.session.sessionId)
        assertThat(limiter.listActive("user-limit-2")).hasSize(1)
    }

    @Test
    fun `해제하면 슬롯이 즉시 반환된다`() {
        val granted = limiter.acquire(acquireCommand(limit = 1, deviceId = "d1")) as AcquireResult.Granted
        assertThat(limiter.release(granted.session.sessionId)).isInstanceOf(ReleaseResult.Released::class.java)
        val again = limiter.acquire(acquireCommand(limit = 1, deviceId = "d2"))
        assertThat(again).isInstanceOf(AcquireResult.Granted::class.java)
    }

    @Test
    fun `하트비트는 TTL을 연장하고 없는 세션은 NotFound 이다`() {
        val granted = limiter.acquire(acquireCommand(limit = 1, ttl = Duration.ofSeconds(2))) as AcquireResult.Granted
        val beat = limiter.heartbeat(granted.session.sessionId, Duration.ofSeconds(5)) as HeartbeatResult.Ok
        assertThat(beat.session.expiresAt).isAfter(granted.session.expiresAt)
        assertThat(limiter.heartbeat("missing", Duration.ofSeconds(5))).isEqualTo(HeartbeatResult.NotFound)
    }

    @Test
    fun `TTL이 지나면 슬롯이 비워져 다시 발급된다`() {
        limiter.acquire(acquireCommand(limit = 1, deviceId = "old", ttl = Duration.ofMillis(200)))
        Thread.sleep(350)
        val again = limiter.acquire(acquireCommand(limit = 1, deviceId = "new", ttl = Duration.ofSeconds(5)))
        assertThat(again).isInstanceOf(AcquireResult.Granted::class.java)
        assertThat(limiter.listActive("user-limit-2")).hasSize(1)
    }

    @Test
    fun `만료 전 조회는 세션 메타를 지우지 않고 만료 후에는 prune가 지운다`() {
        val granted = limiter.acquire(acquireCommand(limit = 1)) as AcquireResult.Granted
        assertThat(limiter.listActive("user-limit-2")).hasSize(1)
        assertThat(redis.hasKey(RedisKeys.session("user-limit-2", granted.session.sessionId))).isTrue()
        assertThat(redis.hasKey(RedisKeys.sidIndex(granted.session.sessionId))).isTrue()
        assertThat(redis.hasKey("csl:session:${granted.session.sessionId}")).isFalse()

        val short = limiter.acquire(
            acquireCommand(userId = "expiring-user", limit = 1, ttl = Duration.ofMillis(200)),
        ) as AcquireResult.Granted
        Thread.sleep(350)
        assertThat(limiter.listActive("expiring-user")).isEmpty()
        assertThat(redis.hasKey(RedisKeys.session("expiring-user", short.session.sessionId))).isFalse()
        assertThat(limiter.listActive("user-limit-2")).hasSize(1)
    }

    @Test
    @Timeout(20)
    fun `한도보다 많은 동시 요청에서도 초과 승인 없이 한도를 지킨다`() {
        val limit = 4
        val threads = 32
        val results = ConcurrentLinkedQueue<AcquireResult>()
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        repeat(threads) { i ->
            pool.submit {
                barrier.await(10, TimeUnit.SECONDS)
                results.add(limiter.acquire(acquireCommand(userId = "race-user", limit = limit, deviceId = "d-$i")))
            }
        }
        pool.shutdown()
        assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue()
        val granted = results.count { it is AcquireResult.Granted }
        val denied = results.count { it is AcquireResult.Denied }
        assertThat(granted).isEqualTo(limit)
        assertThat(denied).isEqualTo(threads - limit)
        assertThat(limiter.listActive("race-user")).hasSize(limit)
    }
}
