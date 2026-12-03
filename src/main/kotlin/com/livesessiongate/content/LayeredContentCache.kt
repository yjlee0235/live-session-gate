package com.livesessiongate.content

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.github.benmanes.caffeine.cache.Cache
import com.livesessiongate.config.AppProperties
import com.livesessiongate.domain.ContentMetadata
import com.livesessiongate.domain.ContentType
import com.livesessiongate.metrics.AppMetrics
import com.livesessiongate.session.RedisKeys
import org.springframework.core.io.ClassPathResource
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.UUID

@Component
class LayeredContentCache(
    private val props: AppProperties,
    private val l1: Cache<String, ContentMetadata>,
    private val redis: StringRedisTemplate,
    private val singleFlight: SingleFlight<String, ContentMetadata>,
    private val objectMapper: ObjectMapper,
    private val metrics: AppMetrics,
    private val invalidation: ContentCacheInvalidation,
) {
    private val revisionScript = stringScript("lua/content-cache-revision.lua")
    private val storeScript = longScript("lua/content-cache-store.lua")
    private val invalidateScript = longScript("lua/content-cache-invalidate.lua")
    private val originInstanceId = props.cache.instanceId.ifBlank { UUID.randomUUID().toString() }

    private data class LoadVersion(val local: Long, val shared: String) {
        fun flightKey(contentId: String) = "$local:$shared:$contentId"
    }

    fun getOrLoad(contentId: String, loader: () -> ContentMetadata): ContentMetadata {
        if (props.cache.l1Enabled) {
            l1.getIfPresent(contentId)?.let {
                metrics.recordCache("l1", "hit")
                return it
            }
            metrics.recordCache("l1", "miss")
        }
        // Capture before reading L2 as well as before a DB load.
        val version = loadVersion()
        if (props.cache.l2Enabled) {
            readL2(contentId)?.let { value ->
                metrics.recordCache("l2", "hit")
                cacheLocally(value, version)
                return value
            }
            metrics.recordCache("l2", "miss")
        }
        return if (props.cache.singleFlightEnabled) {
            singleFlight.execute(version.flightKey(contentId)) { loadAndStore(contentId, loader, version) }
        } else {
            loadAndStore(contentId, loader, version)
        }
    }

    fun prewarm(contentId: String, loader: () -> ContentMetadata): ContentMetadata {
        // Other instances must evict their previous value, and this refresh must not
        // join a loader that started before invalidation.
        invalidate(contentId)
        return loadAndStore(contentId, loader, loadVersion(), forceReload = true)
    }

    fun invalidate(contentId: String) = invalidateShared(contentId)

    fun invalidateAll() = invalidateShared(null)

    private fun invalidateShared(contentId: String?) {
        try {
            val event = ContentCacheInvalidation.Event(
                contentId = contentId,
                scope = if (contentId == null) "ALL" else "ONE",
                originInstanceId = originInstanceId,
            )
            redis.execute(
                invalidateScript,
                listOf(REVISION_KEY, RedisKeys.content(contentId ?: "")),
                UUID.randomUUID().toString(),
                ContentCacheInvalidation.CHANNEL,
                objectMapper.writeValueAsString(event),
                if (contentId == null) "all" else "one",
                "${RedisKeys.content("")}*",
                props.cache.l1PubsubInvalidationEnabled.toString(),
            )
        } finally {
            // The caller does not have to wait for its own asynchronous message.
            invalidation.evictLocal(contentId)
        }
    }

    private fun loadVersion(): LoadVersion {
        val local = invalidation.generation()
        val shared = if (props.cache.l1Enabled || props.cache.l2Enabled) {
            requireNotNull(redis.execute(revisionScript, listOf(REVISION_KEY), UUID.randomUUID().toString()))
        } else {
            ""
        }
        return LoadVersion(local, shared)
    }

    private fun loadAndStore(
        contentId: String,
        loader: () -> ContentMetadata,
        version: LoadVersion,
        forceReload: Boolean = false,
    ): ContentMetadata {
        if (!forceReload && props.cache.l2Enabled) {
            readL2(contentId)?.let { value ->
                cacheLocally(value, version)
                return value
            }
        }
        val value = loader()
        store(value, version)
        return value
    }

    private fun store(value: ContentMetadata, version: LoadVersion) {
        if (!props.cache.l1Enabled && !props.cache.l2Enabled) return
        val stored = redis.execute(
            storeScript,
            listOf(REVISION_KEY, RedisKeys.content(value.contentId)),
            version.shared,
            objectMapper.writeValueAsString(value),
            effectiveTtl(value).toMillis().coerceAtLeast(1).toString(),
            props.cache.l2Enabled.toString(),
        )
        // A load predating any invalidation may finish for its caller, but must
        // not repopulate either cache with the old snapshot.
        if (stored == 1L) cacheLocally(value, version)
    }

    private fun cacheLocally(value: ContentMetadata, version: LoadVersion) {
        if (props.cache.l1Enabled) invalidation.putIfCurrent(value, version.local)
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

    private fun stringScript(path: String) =
        DefaultRedisScript<String>().apply {
            setLocation(ClassPathResource(path))
            setResultType(String::class.java)
        }

    private fun longScript(path: String) =
        DefaultRedisScript<Long>().apply {
            setLocation(ClassPathResource(path))
            setResultType(Long::class.javaObjectType)
        }

    companion object {
        private const val REVISION_KEY = "csl:cache:content:revision"
    }
}
