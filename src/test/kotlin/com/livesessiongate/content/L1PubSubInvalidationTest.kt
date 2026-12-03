package com.livesessiongate.content

import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.github.benmanes.caffeine.cache.Caffeine
import com.livesessiongate.config.AppProperties
import com.livesessiongate.config.ContentCachePubSubConfig
import com.livesessiongate.domain.ContentMetadata
import com.livesessiongate.domain.ContentType
import com.livesessiongate.metrics.AppMetrics
import com.livesessiongate.session.RedisKeys
import com.livesessiongate.support.RedisInfrastructure
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.data.redis.connection.Message
import org.springframework.data.redis.connection.MessageListener
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.listener.ChannelTopic
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

@Timeout(30)
class L1PubSubInvalidationTest {
    private val apps = mutableListOf<App>()
    private val sniffed = CopyOnWriteArrayList<String>()
    private var sniffer: RedisMessageListenerContainer? = null
    private var snifferFactory: LettuceConnectionFactory? = null

    @BeforeEach
    fun resetRedis() {
        val factory = connectionFactory()
        try {
            factory.connection.use { it.serverCommands().flushDb() }
        } finally {
            factory.destroy()
        }
        val sniffFactory = connectionFactory()
        snifferFactory = sniffFactory
        val listener = MessageListener { message: Message, _ ->
            if (message.channel.toString(Charsets.UTF_8) == RedisKeys.CACHE_INVALIDATE_CHANNEL) {
                sniffed.add(message.body.toString(Charsets.UTF_8))
            }
        }
        sniffer = RedisMessageListenerContainer().apply {
            setConnectionFactory(sniffFactory)
            addMessageListener(listener, ChannelTopic(RedisKeys.CACHE_INVALIDATE_CHANNEL))
            afterPropertiesSet()
            start()
        }
    }

    @AfterEach
    fun close() {
        apps.asReversed().forEach { it.close() }
        apps.clear()
        sniffer?.destroy()
        snifferFactory?.destroy()
        sniffed.clear()
    }

    @Test
    fun `A가 무효화하면 B의 L1이 비고 새 값을 다시 읽는다`() {
        val appA = app(instanceId = "instance-a")
        val appB = app(instanceId = "instance-b")
        val old = metadata("live-kickoff", "old")
        val fresh = metadata("live-kickoff", "fresh")
        appA.cache.getOrLoad(old.contentId) { old }
        appB.cache.getOrLoad(old.contentId) { error("B는 L2에서 읽어야 한다") }

        appA.cache.invalidate(old.contentId)
        assertThat(appA.cache.getOrLoad(old.contentId) { fresh }).isEqualTo(fresh)

        await().atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(appB.cache.getOrLoad(old.contentId) { fresh }).isEqualTo(fresh)
        }
        await().atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(sniffed).isNotEmpty()
        }
        val event = jacksonObjectMapper().readValue<ContentCacheInvalidation.Event>(sniffed.single { it.contains("live-kickoff") })
        assertThat(event.originInstanceId).isEqualTo("instance-a")
        assertThat(event.scope).isEqualTo("ONE")
        assertThat(event.contentId).isEqualTo("live-kickoff")
    }

    @Test
    fun `발행을 끄면 B의 L1은 유지되고 로컬 L1만 비운다`() {
        val appA = app(instanceId = "instance-a", publish = false)
        val appB = app(instanceId = "instance-b")
        val old = metadata("live-kickoff", "old")
        appA.cache.getOrLoad(old.contentId) { old }
        appB.cache.getOrLoad(old.contentId) { error("B는 L2에서 읽어야 한다") }
        sniffed.clear()

        appA.cache.invalidate(old.contentId)

        assertThat(appA.cache.getOrLoad(old.contentId) { metadata("live-kickoff", "reloaded") }.title)
            .isEqualTo("reloaded")
        Thread.sleep(400)
        assertThat(appB.cache.getOrLoad(old.contentId) { error("B의 L1이 지워지면 안 된다") }).isEqualTo(old)
        assertThat(sniffed).isEmpty()
    }

    @Test
    fun `전체 무효화는 B의 다른 키 L1도 지운다`() {
        val appA = app(instanceId = "instance-a")
        val appB = app(instanceId = "instance-b")
        val live = metadata("live-kickoff", "live")
        val vod = metadata("vod-sample", "vod")
        appA.cache.getOrLoad(live.contentId) { live }
        appA.cache.getOrLoad(vod.contentId) { vod }
        appB.cache.getOrLoad(live.contentId) { error("L2") }
        appB.cache.getOrLoad(vod.contentId) { error("L2") }

        appA.cache.invalidateAll()

        await().atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(appB.cache.getOrLoad(vod.contentId) { vod.copy(title = "new vod") }.title).isEqualTo("new vod")
        }
    }

    private fun app(instanceId: String, publish: Boolean = true): App =
        App(instanceId, publish).also { apps.add(it) }

    private fun connectionFactory(): LettuceConnectionFactory {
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

    private inner class App(
        instanceId: String,
        publish: Boolean,
    ) : AutoCloseable {
        private val connectionFactory = connectionFactory()
        private val redis = StringRedisTemplate(connectionFactory).apply { afterPropertiesSet() }
        private val mapper = jacksonObjectMapper()
            .registerModule(JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        private val l1 = Caffeine.newBuilder().maximumSize(100).expireAfterWrite(Duration.ofMinutes(5)).build<String, ContentMetadata>()
        private val invalidation = ContentCacheInvalidation(l1, mapper)
        private val container: RedisMessageListenerContainer = ContentCachePubSubConfig()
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
                    cache.l1PubsubInvalidationEnabled = publish
                    cache.instanceId = instanceId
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
