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
        val ttl = maxOf(props.cache.ttl, props.cache.liveTtl, props.cache.vodTtl)
        // 지터로 L2가 조금 더 길 수 있으므로 L1은 기본 TTL의 1.5배로 둔다.
        return Caffeine.newBuilder()
            .maximumSize(props.cache.l1MaxSize)
            .expireAfterWrite(ttl.multipliedBy(3).dividedBy(2))
            .build()
    }

    @Bean
    fun contentSingleFlight(): SingleFlight<String, ContentMetadata> = SingleFlight()
}
