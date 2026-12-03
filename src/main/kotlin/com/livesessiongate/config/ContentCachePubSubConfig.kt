package com.livesessiongate.config

import com.livesessiongate.content.ContentCacheInvalidation
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.listener.ChannelTopic
import org.springframework.data.redis.listener.RedisMessageListenerContainer

@Configuration
class ContentCachePubSubConfig {
    @Bean
    @ConditionalOnProperty(
        name = ["app.cache.l1-pubsub-invalidation-enabled"],
        havingValue = "true",
        matchIfMissing = true,
    )
    fun contentCacheListenerContainer(
        connectionFactory: RedisConnectionFactory,
        invalidation: ContentCacheInvalidation,
    ): RedisMessageListenerContainer = RedisMessageListenerContainer().apply {
        setConnectionFactory(connectionFactory)
        addMessageListener(invalidation, ChannelTopic(ContentCacheInvalidation.CHANNEL))
    }
}
