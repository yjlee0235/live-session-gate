package com.livesessiongate.config

import com.livesessiongate.content.ContentCacheInvalidation
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.listener.ChannelTopic
import org.springframework.data.redis.listener.RedisMessageListenerContainer

@Configuration
class ContentCachePubSubConfig {
    @Bean
    fun contentCacheListenerContainer(
        connectionFactory: RedisConnectionFactory,
        invalidation: ContentCacheInvalidation,
    ): RedisMessageListenerContainer = RedisMessageListenerContainer().apply {
        setConnectionFactory(connectionFactory)
        addMessageListener(invalidation, ChannelTopic(ContentCacheInvalidation.CHANNEL))
    }
}
