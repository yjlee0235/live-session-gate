package com.livesessiongate.session

import com.livesessiongate.config.AppProperties
import com.livesessiongate.api.dto.CreateSessionRequest
import com.livesessiongate.api.error.IdempotencyConflictException
import com.livesessiongate.session.IdempotencyStore
import com.livesessiongate.domain.ContentMetadata
import com.livesessiongate.support.RedisClusterHandle
import com.livesessiongate.support.RedisClusterInfrastructure
import com.livesessiongate.support.acquireCommand
import com.livesessiongate.support.ClusterCacheApp
import com.livesessiongate.support.newClusterCacheApp
import com.livesessiongate.support.testContentMetadata
import com.livesessiongate.support.newLuaService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Timeout(180)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisClusterCompatibilityTest {
    private lateinit var cluster: RedisClusterHandle

    @BeforeAll
    fun startCluster() {
        cluster = RedisClusterInfrastructure.start()
    }

    @AfterAll
    fun stopCluster() {
        if (::cluster.isInitialized) cluster.close()
    }

    @BeforeEach
    fun flush() {
        cluster.flush()
    }

    @Test
    fun `만료된 세션 키를 스크립트 안에서 지우고 한도를 넘기지 않는다`() {
        val service = newLuaService(cluster.newTemplate())
        val userId = "cluster-expire"
        val first = service.acquire(acquireCommand(userId = userId, limit = 1, ttl = Duration.ofMillis(300)))
        assertThat(first).isInstanceOf(AcquireResult.Granted::class.java)
        Thread.sleep(500)
        val second = service.acquire(
            acquireCommand(userId = userId, limit = 1, ttl = Duration.ofSeconds(30), deviceId = "other-device"),
        )
        assertThat(second).isInstanceOf(AcquireResult.Granted::class.java)
        assertThat(second.activeCount).isEqualTo(1)
        assertThat(service.listActive(userId)).hasSize(1)
    }

    @Test
    fun `evict-lru로 끊긴 세션의 heartbeat는 EVICTED다`() {
        val service = newLuaService(cluster.newTemplate(), policy = "evict-lru")
        val userId = "cluster-evict"
        val first = service.acquire(acquireCommand(userId = userId, deviceId = "phone", limit = 1))
        Thread.sleep(30)
        val second = service.acquire(acquireCommand(userId = userId, deviceId = "tablet", limit = 1))
        val granted = second as AcquireResult.Granted
        assertThat(granted.evictedSessionId).isEqualTo((first as AcquireResult.Granted).session.sessionId)
        val heartbeat = service.heartbeat(first.session.sessionId, Duration.ofSeconds(30))
        assertThat(heartbeat).isInstanceOf(HeartbeatResult.Evicted::class.java)
    }

    @Test
    fun `flush는 슬롯이 다른 sid 인덱스를 각각 지운다`() {
        val redis = cluster.newTemplate()
        val service = newLuaService(redis)
        val userId = "cluster-flush"
        val first = service.acquire(acquireCommand(userId = userId, deviceId = "phone", limit = 2)) as AcquireResult.Granted
        val second = service.acquire(acquireCommand(userId = userId, deviceId = "tablet", limit = 2)) as AcquireResult.Granted
        service.flush(userId)
        assertThat(redis.hasKey(RedisKeys.sidIndex(first.session.sessionId))).isFalse()
        assertThat(redis.hasKey(RedisKeys.sidIndex(second.session.sessionId))).isFalse()
        assertThat(service.listActive(userId)).isEmpty()
    }

    @Test
    fun `개별 무효화는 해당 키만 지우고 전체 무효화는 다른 서버의 로컬 캐시를 비운다`() {
        val appA = app("cluster-a")
        val appB = app("cluster-b")
        try {
            val live = metadata("live-kickoff", "old")
            val vod = metadata("vod-sample", "old")
            appA.cache.getOrLoad(live.contentId) { live }
            appA.cache.getOrLoad(vod.contentId) { vod }
            appB.cache.getOrLoad(live.contentId) { error("공유 캐시에 있어야 한다") }
            appB.cache.getOrLoad(vod.contentId) { error("공유 캐시에 있어야 한다") }

            appA.cache.invalidate(live.contentId)
            await().atMost(Duration.ofSeconds(5)).untilAsserted {
                assertThat(appB.cache.getOrLoad(live.contentId) { live.copy(title = "fresh") }.title).isEqualTo("fresh")
            }
            assertThat(appB.cache.getOrLoad(vod.contentId) { error("다른 콘텐츠 로컬 캐시는 유지된다") }).isEqualTo(vod)

            appA.cache.invalidateAll()
            await().atMost(Duration.ofSeconds(5)).untilAsserted {
                assertThat(appB.cache.getOrLoad(vod.contentId) { vod.copy(title = "new vod") }.title).isEqualTo("new vod")
            }
        } finally {
            appB.close()
            appA.close()
        }
    }


    @Test
    fun `heartbeat 성공은 TTL을 연장하고 release 성공은 세션과 sid 인덱스를 지운다`() {
        val redis = cluster.newTemplate()
        val service = newLuaService(redis)
        val userId = "cluster-success"
        val acquired = service.acquire(
            acquireCommand(userId = userId, deviceId = "phone", limit = 2, ttl = Duration.ofSeconds(2)),
        ) as AcquireResult.Granted

        val heartbeat = service.heartbeat(acquired.session.sessionId, Duration.ofSeconds(30))
        assertThat(heartbeat).isInstanceOf(HeartbeatResult.Ok::class.java)
        assertThat((heartbeat as HeartbeatResult.Ok).session.expiresAt).isAfter(acquired.session.expiresAt)

        val released = service.release(acquired.session.sessionId)
        assertThat(released).isInstanceOf(ReleaseResult.Released::class.java)
        assertThat(service.listActive(userId)).isEmpty()
        assertThat(redis.hasKey(RedisKeys.sidIndex(acquired.session.sessionId))).isFalse()
    }

    @Test
    fun `prewarm은 공유 캐시에 값을 올리고 다른 인스턴스가 DB 없이 읽는다`() {
        val appA = app("prewarm-a")
        val appB = app("prewarm-b")
        try {
            val fresh = metadata("live-prewarm", "fresh")
            appA.cache.prewarm(fresh.contentId) { fresh }
            val loaded = appB.cache.getOrLoad(fresh.contentId) { error("prewarm 값이 공유 캐시에 있어야 한다") }
            assertThat(loaded).isEqualTo(fresh)
        } finally {
            appB.close()
            appA.close()
        }
    }

    @Test
    fun `멱등성 claim은 단일 키 Lua라 클러스터에서 재시도와 충돌을 구분한다`() {
        val redis = cluster.newTemplate()
        val store = IdempotencyStore(redis, AppProperties())
        val request = CreateSessionRequest(userId = "cluster-idem", contentId = "live-kickoff", deviceId = "phone")

        assertThatCode { store.claim(request, "retry-key") }.doesNotThrowAnyException()
        assertThatCode { store.claim(request, "retry-key") }.doesNotThrowAnyException()
        assertThatThrownBy { store.claim(request.copy(deviceId = "tablet"), "retry-key") }
            .isInstanceOf(IdempotencyConflictException::class.java)
    }

    @Test
    fun `cold cache 동시 조회에서 single-flight는 인스턴스 안에서만 합쳐진다`() {
        val appA = app("cold-a")
        val appB = app("cold-b")
        val pool = Executors.newFixedThreadPool(2)
        try {
            val meta = metadata("live-cold", "fresh")
            val barrier = CyclicBarrier(2)
            val loads = AtomicInteger()
            val loader = {
                loads.incrementAndGet()
                barrier.await(5, TimeUnit.SECONDS)
                meta
            }
            val first = pool.submit<ContentMetadata> { appA.cache.getOrLoad(meta.contentId, loader) }
            val second = pool.submit<ContentMetadata> { appB.cache.getOrLoad(meta.contentId, loader) }

            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(meta)
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(meta)
            assertThat(loads.get()).isEqualTo(2)
        } finally {
            pool.shutdownNow()
            appB.close()
            appA.close()
        }
    }


    @Test
    fun `hash tag가 비는 userId도 모든 세션 키를 같은 슬롯에 둔다`() {
        val service = newLuaService(cluster.newTemplate())
        listOf("}leading", "a}b", "{nested").forEachIndexed { index, userId ->
            val acquired = service.acquire(
                acquireCommand(userId = userId, deviceId = "device-$index", limit = 1, ttl = Duration.ofSeconds(30)),
            )
            assertThat(acquired).isInstanceOf(AcquireResult.Granted::class.java)
            val sessionId = (acquired as AcquireResult.Granted).session.sessionId
            assertThat(service.heartbeat(sessionId, Duration.ofSeconds(30)))
                .isInstanceOf(HeartbeatResult.Ok::class.java)
            assertThat(service.release(sessionId)).isInstanceOf(ReleaseResult.Released::class.java)
            assertThat(service.listActive(userId)).isEmpty()
        }
    }

    private fun app(instanceId: String): ClusterCacheApp = newClusterCacheApp(cluster, instanceId)

    private fun metadata(contentId: String, title: String) = testContentMetadata(contentId, title)

}
