package com.livesessiongate.content

import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.benmanes.caffeine.cache.Caffeine
import com.livesessiongate.config.AppProperties
import com.livesessiongate.config.ContentCachePubSubConfig
import com.livesessiongate.domain.ContentMetadata
import com.livesessiongate.domain.ContentType
import com.livesessiongate.metrics.AppMetrics
import com.livesessiongate.support.RedisInfrastructure
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Timeout(30)
class ContentCacheInvalidationIntegrationTest {
    private val apps = mutableListOf<AppFixture>()

    @BeforeEach
    fun resetRedis() {
        val factory = newConnectionFactory()
        try {
            factory.connection.use { it.serverCommands().flushDb() }
        } finally {
            factory.destroy()
        }
    }

    @AfterEach
    fun closeApps() {
        apps.asReversed().forEach { it.close() }
        apps.clear()
    }

    @Test
    fun `한 앱의 개별 무효화는 다른 앱의 해당 L1만 제거한다`() {
        val appA = newApp()
        val appB = newApp()
        val old = metadata("live-kickoff", "old")
        val fresh = metadata("live-kickoff", "fresh")
        val other = metadata("vod-sample", "unchanged")
        appA.cache.getOrLoad(old.contentId) { old }
        appB.cache.getOrLoad(old.contentId) { error("L2에 기존 값이 있어야 한다") }
        appB.cache.getOrLoad(other.contentId) { other }

        appA.cache.invalidate(old.contentId)

        await().atMost(Duration.ofSeconds(5)).untilAsserted {
            assertThat(appB.cache.getOrLoad(old.contentId) { fresh }).isEqualTo(fresh)
        }
        assertThat(appB.cache.getOrLoad(other.contentId) { error("다른 키는 제거되면 안 된다") })
            .isEqualTo(other)
        assertThat(appA.cache.getOrLoad(old.contentId) { error("다른 앱이 갱신한 L2를 사용해야 한다") })
            .isEqualTo(fresh)
    }

    @Test
    fun `전체 무효화는 다른 앱의 L1을 비우고 이전 공유 캐시는 다시 읽지 않는다`() {
        val appA = newApp()
        val appB = newApp()
        val oldLive = metadata("live-kickoff", "old live")
        val oldVod = metadata("vod-sample", "old vod")
        val newLive = oldLive.copy(title = "new live")
        val newVod = oldVod.copy(title = "new vod")
        listOf(oldLive, oldVod).forEach { value ->
            appA.cache.getOrLoad(value.contentId) { value }
            appB.cache.getOrLoad(value.contentId) { error("L2에 기존 값이 있어야 한다") }
        }

        appA.cache.invalidateAll()

        await().atMost(Duration.ofSeconds(5)).untilAsserted {
            assertThat(appB.cache.getOrLoad(oldLive.contentId) { newLive }).isEqualTo(newLive)
            assertThat(appB.cache.getOrLoad(oldVod.contentId) { newVod }).isEqualTo(newVod)
        }
    }

    @Test
    fun `prewarm으로 갱신한 값은 다른 앱에서도 기존 L1 대신 조회된다`() {
        val appA = newApp()
        val appB = newApp()
        val old = metadata("live-kickoff", "old")
        val fresh = old.copy(title = "prewarmed")
        appA.cache.getOrLoad(old.contentId) { old }
        appB.cache.getOrLoad(old.contentId) { error("L2에 기존 값이 있어야 한다") }

        assertThat(appA.cache.prewarm(old.contentId) { fresh }).isEqualTo(fresh)

        await().atMost(Duration.ofSeconds(5)).untilAsserted {
            assertThat(appB.cache.getOrLoad(old.contentId) { error("prewarm이 L2를 채워야 한다") })
                .isEqualTo(fresh)
        }
    }

    @Test
    fun `무효화 전에 시작된 로더는 구독이 끊겨도 오래된 값을 공유 L2에 다시 넣지 않는다`() {
        val appA = newApp()
        val appB = newApp()
        val old = metadata("live-kickoff", "old")
        val fresh = old.copy(title = "fresh")
        val loaderStarted = CountDownLatch(1)
        val finishLoader = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        appA.container.stop()
        try {
            val pending = executor.submit<ContentMetadata> {
                appA.cache.getOrLoad(old.contentId) {
                    loaderStarted.countDown()
                    check(finishLoader.await(10, TimeUnit.SECONDS)) { "loader release timed out" }
                    old
                }
            }
            assertThat(loaderStarted.await(5, TimeUnit.SECONDS)).isTrue()

            appB.cache.invalidate(old.contentId)
            finishLoader.countDown()
            pending.get(5, TimeUnit.SECONDS)

            // A는 이벤트를 놓쳤다. 새 앱이 fresh를 조회해야 공유 저장도 차단되었음을 알 수 있다.
            val appC = newApp()
            assertThat(appC.cache.getOrLoad(old.contentId) { fresh }).isEqualTo(fresh)
            appA.container.start()
            await().atMost(Duration.ofSeconds(5)).untilAsserted {
                assertThat(appA.cache.getOrLoad(old.contentId) { error("새 L2 값을 사용해야 한다") })
                    .isEqualTo(fresh)
            }
        } finally {
            finishLoader.countDown()
            executor.shutdownNow()
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test
    fun `무효화 직후 요청은 이전 single-flight 조회에 합쳐지지 않는다`() {
        val app = newApp()
        val old = metadata("live-kickoff", "old")
        val fresh = old.copy(title = "fresh")
        val loaderStarted = CountDownLatch(1)
        val finishLoader = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val pending = executor.submit<ContentMetadata> {
                app.cache.getOrLoad(old.contentId) {
                    loaderStarted.countDown()
                    check(finishLoader.await(10, TimeUnit.SECONDS))
                    old
                }
            }
            assertThat(loaderStarted.await(5, TimeUnit.SECONDS)).isTrue()
            app.cache.invalidate(old.contentId)

            // Complete the new read while the old loader is still blocked.
            val afterInvalidation = executor.submit<ContentMetadata> {
                app.cache.getOrLoad(old.contentId) { fresh }
            }
            assertThat(afterInvalidation.get(5, TimeUnit.SECONDS)).isEqualTo(fresh)
            finishLoader.countDown()
            pending.get(5, TimeUnit.SECONDS)
            val otherApp = newApp()
            assertThat(otherApp.cache.getOrLoad(old.contentId) { error("새 L2 값이 유지되어야 한다") })
                .isEqualTo(fresh)
        } finally {
            finishLoader.countDown()
            executor.shutdownNow()
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test
    fun `구독 중단 중 놓친 무효화는 재구독할 때 L1 전체 제거로 회복한다`() {
        val appA = newApp()
        val appB = newApp()
        val old = metadata("live-kickoff", "old")
        val fresh = old.copy(title = "fresh")
        appA.cache.getOrLoad(old.contentId) { old }
        appB.cache.getOrLoad(old.contentId) { error("L2에 기존 값이 있어야 한다") }
        appB.container.stop()

        appA.cache.prewarm(old.contentId) { fresh }
        assertThat(appB.cache.getOrLoad(old.contentId) { error("중단 중에는 기존 L1이 남는다") })
            .isEqualTo(old)
        appB.container.start()

        await().atMost(Duration.ofSeconds(5)).untilAsserted {
            assertThat(appB.cache.getOrLoad(old.contentId) { error("재구독 후에는 최신 L2를 읽어야 한다") })
                .isEqualTo(fresh)
        }
    }

    private fun newApp(): AppFixture = AppFixture().also { apps.add(it) }

    private fun newConnectionFactory(): LettuceConnectionFactory {
        val handle = RedisInfrastructure.handle
        return LettuceConnectionFactory(RedisStandaloneConfiguration(handle.host, handle.port)).apply {
            afterPropertiesSet()
            start()
        }
    }

    private fun metadata(contentId: String, title: String) = ContentMetadata(
        contentId = contentId,
        title = title,
        contentType = if (contentId.startsWith("live")) ContentType.LIVE else ContentType.VOD,
        manifestUrl = "https://manifest.example.local/$contentId/master.m3u8",
        liveStartAt = null,
    )

    private inner class AppFixture : AutoCloseable {
        private val connectionFactory = newConnectionFactory()
        private val redis = StringRedisTemplate(connectionFactory).apply { afterPropertiesSet() }
        private val mapper = jacksonObjectMapper()
            .registerModule(JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        private val l1 = Caffeine.newBuilder()
            .maximumSize(100)
            .expireAfterWrite(Duration.ofMinutes(5))
            .build<String, ContentMetadata>()
        private val invalidation = ContentCacheInvalidation(l1, mapper)
        val container: RedisMessageListenerContainer = ContentCachePubSubConfig()
            .contentCacheListenerContainer(connectionFactory, invalidation)
        val cache: LayeredContentCache

        init {
            try {
                container.afterPropertiesSet()
                container.start()
                val props = AppProperties().apply {
                    cache.l1Enabled = true
                    cache.l2Enabled = true
                    cache.singleFlightEnabled = true
                    cache.ttlJitterEnabled = false
                    cache.liveTtl = Duration.ofMinutes(5)
                    cache.vodTtl = Duration.ofMinutes(5)
                }
                cache = LayeredContentCache(
                    props = props,
                    l1 = l1,
                    redis = redis,
                    singleFlight = SingleFlight(),
                    objectMapper = mapper,
                    metrics = AppMetrics(SimpleMeterRegistry()),
                    invalidation = invalidation,
                )
            } catch (error: Throwable) {
                close()
                throw error
            }
        }

        override fun close() {
            try {
                container.destroy()
            } finally {
                connectionFactory.destroy()
            }
        }
    }
}
