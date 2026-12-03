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

@Timeout(20)
class LuaLruEvictionTest {
    private val redisHandle = RedisInfrastructure.handle
    private lateinit var redis: StringRedisTemplate
    private lateinit var limiter: LuaConcurrentLimitService

    @BeforeEach
    fun setUp() {
        redis = redisHandle.newTemplate()
        redisHandle.flush(redis)
        limiter = newLuaService(redis, policy = "evict-lru")
    }

    @Test
    fun `가장 오래 활동이 없는 세션을 밀어내고 새 세션을 발급한다`() {
        val first = limiter.acquire(acquireCommand(userId = "lru-user", limit = 2, deviceId = "a")) as AcquireResult.Granted
        Thread.sleep(30)
        val second = limiter.acquire(acquireCommand(userId = "lru-user", limit = 2, deviceId = "b")) as AcquireResult.Granted
        Thread.sleep(30)
        val refreshed = limiter.heartbeat(first.session.sessionId, Duration.ofSeconds(30))
        assertThat(refreshed).isInstanceOf(HeartbeatResult.Ok::class.java)

        val third = limiter.acquire(acquireCommand(userId = "lru-user", limit = 2, deviceId = "c")) as AcquireResult.Granted
        assertThat(third.evictedSessionId).isEqualTo(second.session.sessionId)
        assertThat(third.evictedDeviceId).isEqualTo("b")
        assertThat(limiter.listActive("lru-user").map { it.sessionId })
            .containsExactlyInAnyOrder(first.session.sessionId, third.session.sessionId)

        val evicted = limiter.heartbeat(second.session.sessionId, Duration.ofSeconds(30))
        assertThat(evicted).isInstanceOf(HeartbeatResult.Evicted::class.java)
        assertThat((evicted as HeartbeatResult.Evicted).reason).isEqualTo(RedisKeys.EVICTED_REASON)
        assertThat(redis.hasKey(RedisKeys.evictedLookup(second.session.sessionId))).isTrue()
    }

    @Test
    fun `한도가 가득해도 같은 deviceId 는 재사용하고 자신을 밀어내지 않는다`() {
        val first = limiter.acquire(acquireCommand(userId = "reuse-user", limit = 1, deviceId = "phone")) as AcquireResult.Granted
        val again = limiter.acquire(acquireCommand(userId = "reuse-user", limit = 1, deviceId = "phone"))
        assertThat(again).isInstanceOf(AcquireResult.Reused::class.java)
        assertThat((again as AcquireResult.Reused).session.sessionId).isEqualTo(first.session.sessionId)
        assertThat(limiter.listActive("reuse-user")).hasSize(1)
    }

    @Test
    fun `퇴출된 세션을 종료하면 이미 닫힌 것으로 본다`() {
        limiter.acquire(acquireCommand(userId = "close-user", limit = 1, deviceId = "old"))
        val next = limiter.acquire(acquireCommand(userId = "close-user", limit = 1, deviceId = "new")) as AcquireResult.Granted
        val closed = limiter.release(next.evictedSessionId!!)
        assertThat(closed).isEqualTo(ReleaseResult.AlreadyClosed)
    }

    @Test
    fun `동시 발급에서도 활성 세션은 한도를 넘지 않고 거절은 없다`() {
        val limit = 4
        val threads = 32
        val results = ConcurrentLinkedQueue<AcquireResult>()
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        repeat(threads) { i ->
            pool.submit {
                barrier.await(10, TimeUnit.SECONDS)
                results.add(limiter.acquire(acquireCommand(userId = "lru-race", limit = limit, deviceId = "d-$i")))
            }
        }
        pool.shutdown()
        assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue()
        assertThat(results).hasSize(threads)
        assertThat(results.count { it is AcquireResult.Denied }).isZero()
        assertThat(results.count { it is AcquireResult.Granted }).isEqualTo(threads)
        assertThat(results.count { it is AcquireResult.Granted && it.evictedSessionId != null }).isEqualTo(threads - limit)
        assertThat(limiter.listActive("lru-race")).hasSize(limit)
    }

    @Test
    fun `flush 와 동시에 발급해도 한도를 넘기지 않는다`() {
        val limit = 2
        val pool = Executors.newFixedThreadPool(8)
        val barrier = CyclicBarrier(8)
        repeat(8) { i ->
            pool.submit {
                barrier.await(5, TimeUnit.SECONDS)
                if (i % 2 == 0) limiter.flush("flush-user")
                else limiter.acquire(acquireCommand(userId = "flush-user", limit = limit, deviceId = "d-$i"))
            }
        }
        pool.shutdown()
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
        assertThat(limiter.listActive("flush-user").size).isLessThanOrEqualTo(limit)
    }
}
