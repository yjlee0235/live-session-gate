package com.livesessiongate.content

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.github.benmanes.caffeine.cache.Cache
import com.livesessiongate.domain.ContentMetadata
import com.livesessiongate.session.RedisKeys
import org.slf4j.LoggerFactory
import org.springframework.data.redis.connection.Message
import org.springframework.data.redis.connection.MessageListener
import org.springframework.data.redis.connection.SubscriptionListener
import org.springframework.stereotype.Component

/** 공유 메시지는 L1만 지운다. L2를 지우거나 다시 발행하지 않아 전파 루프가 없다. */
@Component
class ContentCacheInvalidation(
    private val l1: Cache<String, ContentMetadata>,
    private val objectMapper: ObjectMapper,
) : MessageListener, SubscriptionListener {
    /**
     * 자기 메시지도 그대로 evict한다. 호출 인스턴스는 이미 로컬 L1을 지웠고, Caffeine invalidate는 멱등이다.
     */
    data class Event(
        val contentId: String? = null,
        val scope: String? = null,
        val originInstanceId: String? = null,
    )

    private val log = LoggerFactory.getLogger(javaClass)
    private val monitor = Any()
    private var generation = 0L

    fun generation(): Long = synchronized(monitor) { generation }

    fun putIfCurrent(value: ContentMetadata, expectedGeneration: Long) = synchronized(monitor) {
        if (generation == expectedGeneration) l1.put(value.contentId, value)
    }

    fun evictLocal(contentId: String?) = synchronized(monitor) {
        generation++
        if (contentId == null) l1.invalidateAll() else l1.invalidate(contentId)
    }

    override fun onMessage(message: Message, pattern: ByteArray?) {
        if (message.channel.toString(Charsets.UTF_8) != CHANNEL) return
        val event = try {
            objectMapper.readValue<Event>(message.body)
        } catch (ex: Exception) {
            log.warn("Ignoring malformed content cache invalidation event", ex)
            return
        }
        val evictAll = event.scope == "ALL" || event.contentId == null
        evictLocal(if (evictAll) null else event.contentId)
    }

    override fun onChannelSubscribed(channel: ByteArray, count: Long) {
        if (channel.toString(Charsets.UTF_8) == CHANNEL) {
            // Pub/Sub does not replay messages missed during disconnection.
            evictLocal(null)
        }
    }

    companion object {
        const val CHANNEL = RedisKeys.CACHE_INVALIDATE_CHANNEL
    }
}
