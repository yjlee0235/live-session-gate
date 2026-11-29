package com.livesessiongate.content

import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.benmanes.caffeine.cache.Caffeine
import com.livesessiongate.config.AppProperties
import com.livesessiongate.domain.ContentMetadata
import com.livesessiongate.domain.ContentType
import com.livesessiongate.metrics.AppMetrics
import com.livesessiongate.support.RedisInfrastructure
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Duration
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LayeredContentCacheStampedeTest {
    private val redisHandle = RedisInfrastructure.handle
    private lateinit var redis: StringRedisTemplate
    private val mapper = jacksonObjectMapper()
        .registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    @BeforeEach
    fun setUp() {
        redis = redisHandle.newTemplate()
        redisHandle.flush(redis)
    }

    @Test
    @Timeout(20)
    fun `single-flight 가 꺼져 있으면 동시에 원본 로더가 여러 번 호출된다`() {
        val cache = newCache(singleFlight = false, l1 = false, l2 = false)
        val loads = AtomicInteger()
        val threads = 20
        runConcurrent(threads) {
            cache.getOrLoad("live-kickoff") { slowLoad(loads) }
        }
        assertThat(loads.get()).isGreaterThan(1)
    }

    @Test
    @Timeout(20)
    fun `single-flight 가 켜져 있으면 같은 키의 원본 로더는 한 번만 호출된다`() {
        val cache = newCache(singleFlight = true, l1 = false, l2 = true)
        val loads = AtomicInteger()
        val threads = 20
        runConcurrent(threads) {
            cache.getOrLoad("live-kickoff") { slowLoad(loads) }
        }
        assertThat(loads.get()).isEqualTo(1)
    }

    @Test
    fun `L2에 값이 있으면 로더를 호출하지 않는다`() {
        val cache = newCache(singleFlight = true, l1 = false, l2 = true)
        val loads = AtomicInteger()
        cache.getOrLoad("live-kickoff") { slowLoad(loads) }
        cache.getOrLoad("live-kickoff") { slowLoad(loads) }
        assertThat(loads.get()).isEqualTo(1)
    }

    @Test
    fun `invalidate 이후에는 다시 로더를 호출한다`() {
        val cache = newCache(singleFlight = true, l1 = true, l2 = true)
        val loads = AtomicInteger()
        cache.getOrLoad("live-kickoff") { slowLoad(loads) }
        cache.invalidate("live-kickoff")
        cache.getOrLoad("live-kickoff") { slowLoad(loads) }
        assertThat(loads.get()).isEqualTo(2)
    }

    @Test
    fun `prewarm 은 값을 미리 채워 다음 조회에서 로더를 건너뛴다`() {
        val cache = newCache(singleFlight = true, l1 = true, l2 = true)
        val loads = AtomicInteger()
        cache.prewarm("live-kickoff") { slowLoad(loads) }
        cache.getOrLoad("live-kickoff") { slowLoad(loads) }
        assertThat(loads.get()).isEqualTo(1)
    }

    private fun newCache(singleFlight: Boolean, l1: Boolean, l2: Boolean): LayeredContentCache {
        val props = AppProperties().apply {
            cache.singleFlightEnabled = singleFlight
            cache.l1Enabled = l1
            cache.l2Enabled = l2
            cache.ttlJitterEnabled = false
            cache.liveTtl = Duration.ofSeconds(30)
            cache.vodTtl = Duration.ofSeconds(30)
        }
        val caffeine = Caffeine.newBuilder().maximumSize(100).expireAfterWrite(Duration.ofMinutes(5)).build<String, ContentMetadata>()
        return LayeredContentCache(
            props = props,
            l1 = caffeine,
            redis = redis,
            singleFlight = SingleFlight(),
            objectMapper = mapper,
            metrics = AppMetrics(SimpleMeterRegistry()),
            invalidation = ContentCacheInvalidation(caffeine, mapper),
        )
    }

    private fun slowLoad(loads: AtomicInteger): ContentMetadata {
        Thread.sleep(50)
        loads.incrementAndGet()
        return ContentMetadata(
            contentId = "live-kickoff",
            title = "파이널 킥오프 라이브",
            contentType = ContentType.LIVE,
            manifestUrl = "https://manifest.example.local/live-kickoff/master.m3u8",
            liveStartAt = null,
        )
    }

    private fun runConcurrent(threads: Int, action: () -> Unit) {
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        val futures = List(threads) {
            pool.submit {
                barrier.await(10, TimeUnit.SECONDS)
                action()
            }
        }
        try {
            futures.forEach { it.get(15, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue()
        }
    }
}
