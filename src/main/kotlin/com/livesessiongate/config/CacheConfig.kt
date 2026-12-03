package com.livesessiongate.config

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.livesessiongate.content.SingleFlight
import com.livesessiongate.domain.ContentMetadata
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class CacheConfig {
    @Bean
    fun contentL1Cache(props: AppProperties): Cache<String, ContentMetadata> {
        // Pub/Sub은 at-most-once이므로 L1 TTL을 L2보다 짧게 둔다.
        // maximumSize 퇴출은 W-TinyLFU이다. LRU가 아니다.
        return Caffeine.newBuilder()
            .maximumSize(props.cache.l1MaxSize)
            .expireAfterWrite(props.cache.l1Ttl)
            .build()
    }

    @Bean
    fun contentSingleFlight(): SingleFlight<String, ContentMetadata> = SingleFlight()
}
