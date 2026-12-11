package com.livesessiongate.support

import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.benmanes.caffeine.cache.Caffeine
import com.livesessiongate.config.AppProperties
import com.livesessiongate.config.ContentCachePubSubConfig
import com.livesessiongate.content.ContentCacheInvalidation
import com.livesessiongate.content.LayeredContentCache
import com.livesessiongate.content.SingleFlight
import com.livesessiongate.domain.ContentMetadata
import com.livesessiongate.domain.ContentType
import com.livesessiongate.metrics.AppMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import java.time.Duration

class ClusterCacheApp(
    instanceId: String,
    private val redis: StringRedisTemplate,
    private val factory: LettuceConnectionFactory,
) : AutoCloseable {
    private val mapper = jacksonObjectMapper()
        .registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    private val l1 = Caffeine.newBuilder().maximumSize(100).expireAfterWrite(Duration.ofMinutes(5)).build<String, ContentMetadata>()
    private val invalidation = ContentCacheInvalidation(l1, mapper)
    private val container: RedisMessageListenerContainer = ContentCachePubSubConfig()
        .contentCacheListenerContainer(requireNotNull(redis.connectionFactory), invalidation)
    val cache: LayeredContentCache

    init {
        container.afterPropertiesSet()
        container.start()
        val props = AppProperties().apply {
            cache.l1Enabled = true
            cache.l2Enabled = true
            cache.singleFlightEnabled = true
            cache.ttlJitterEnabled = false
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
    }

    override fun close() {
        container.destroy()
        factory.destroy()
    }
}

fun newClusterCacheApp(cluster: RedisClusterHandle, instanceId: String): ClusterCacheApp {
    val factory = cluster.newFactory()
    val redis = StringRedisTemplate(factory).apply { afterPropertiesSet() }
    return ClusterCacheApp(instanceId, redis, factory)
}

fun testContentMetadata(contentId: String, title: String) = ContentMetadata(
    contentId = contentId,
    title = title,
    contentType = if (contentId.startsWith("live")) ContentType.LIVE else ContentType.VOD,
    manifestUrl = "https://manifest.example.local/$contentId/master.m3u8",
    liveStartAt = null,
)
