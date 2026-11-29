package com.livesessiongate.content

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.github.benmanes.caffeine.cache.Cache
import com.livesessiongate.domain.ContentMetadata
import org.slf4j.LoggerFactory
import org.springframework.data.redis.connection.Message
import org.springframework.data.redis.connection.MessageListener
import org.springframework.data.redis.connection.SubscriptionListener
import org.springframework.stereotype.Component

/** Shared messages only evict L1; they never delete L2 or publish again. */
@Component
class ContentCacheInvalidation(
    private val l1: Cache<String, ContentMetadata>,
    private val objectMapper: ObjectMapper,
) : MessageListener, SubscriptionListener {
    data class Event(val contentId: String?)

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
        evictLocal(event.contentId)
    }

    override fun onChannelSubscribed(channel: ByteArray, count: Long) {
        if (channel.toString(Charsets.UTF_8) == CHANNEL) {
            // Pub/Sub does not replay messages missed during disconnection.
            evictLocal(null)
        }
    }

    companion object {
        const val CHANNEL = "csl:cache:content:invalidate"
    }
}
