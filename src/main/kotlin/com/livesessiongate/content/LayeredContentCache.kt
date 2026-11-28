package com.livesessiongate.content

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.github.benmanes.caffeine.cache.Cache
import com.livesessiongate.config.AppProperties
import com.livesessiongate.domain.ContentMetadata
import com.livesessiongate.domain.ContentType
import com.livesessiongate.metrics.AppMetrics
import com.livesessiongate.session.RedisKeys
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.time.Duration

@Component
class LayeredContentCache(
    private val props: AppProperties,
    private val l1: Cache<String, ContentMetadata>,
    private val redis: StringRedisTemplate,
    private val singleFlight: SingleFlight<String, ContentMetadata>,
    private val objectMapper: ObjectMapper,
    private val metrics: AppMetrics,
) {
    fun getOrLoad(contentId: String, loader: () -> ContentMetadata): ContentMetadata {
        if (props.cache.l1Enabled) {
            l1.getIfPresent(contentId)?.let {
                metrics.recordCache("l1", "hit")
                return it
            }
            metrics.recordCache("l1", "miss")
        }
        if (props.cache.l2Enabled) {
            readL2(contentId)?.let { value ->
                metrics.recordCache("l2", "hit")
                if (props.cache.l1Enabled) {
                    l1.put(contentId, value)
                }
                return value
            }
            metrics.recordCache("l2", "miss")
        }
        return if (props.cache.singleFlightEnabled) {
            singleFlight.execute(contentId) { loadAndStore(contentId, loader) }
        } else {
            loadAndStore(contentId, loader)
        }
    }

    fun prewarm(contentId: String, loader: () -> ContentMetadata): ContentMetadata {
        val value = if (props.cache.singleFlightEnabled) {
            singleFlight.execute(contentId) { loadAndStore(contentId, loader, forceReload = true) }
        } else {
            loadAndStore(contentId, loader, forceReload = true)
        }
        return value
    }

    fun invalidate(contentId: String) {
        l1.invalidate(contentId)
        redis.delete(RedisKeys.content(contentId))
    }

    fun invalidateAll() {
        l1.invalidateAll()
        val keys = redis.keys("${RedisKeys.content("")}*")
        if (!keys.isNullOrEmpty()) {
            redis.delete(keys)
        }
    }

    private fun loadAndStore(
        contentId: String,
        loader: () -> ContentMetadata,
        forceReload: Boolean = false,
    ): ContentMetadata {
        if (!forceReload && props.cache.l2Enabled) {
            readL2(contentId)?.let { value ->
                if (props.cache.l1Enabled) {
                    l1.put(contentId, value)
                }
                return value
            }
        }
        val value = loader()
        store(value)
        return value
    }

    private fun store(value: ContentMetadata) {
        val ttl = effectiveTtl(value)
        if (props.cache.l2Enabled) {
            redis.opsForValue().set(RedisKeys.content(value.contentId), objectMapper.writeValueAsString(value), ttl)
        }
        if (props.cache.l1Enabled) {
            l1.put(value.contentId, value)
        }
    }

    private fun effectiveTtl(value: ContentMetadata): Duration {
        val base = when (value.contentType) {
            ContentType.LIVE -> props.cache.liveTtl
            ContentType.VOD -> props.cache.vodTtl
        }
        return TtlJitter.apply(base, props.cache.jitterRatio, props.cache.ttlJitterEnabled)
    }

    private fun readL2(contentId: String): ContentMetadata? {
        val json = redis.opsForValue().get(RedisKeys.content(contentId)) ?: return null
        return runCatching { objectMapper.readValue<ContentMetadata>(json) }.getOrNull()
    }
}
