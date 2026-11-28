package com.livesessiongate.config

import com.livesessiongate.session.ConcurrentLimitService
import com.livesessiongate.session.LuaConcurrentLimitService
import com.livesessiongate.session.NaiveConcurrentLimitService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import java.time.Clock

@Configuration
class LimiterConfig {
    @Bean
    @ConditionalOnProperty(name = ["app.session.limiter"], havingValue = "lua", matchIfMissing = true)
    fun luaConcurrentLimitService(
        redis: StringRedisTemplate,
        acquireScript: DefaultRedisScript<List<*>>,
        heartbeatScript: DefaultRedisScript<List<*>>,
        releaseScript: DefaultRedisScript<List<*>>,
        clock: Clock,
    ): ConcurrentLimitService =
        LuaConcurrentLimitService(redis, acquireScript, heartbeatScript, releaseScript, clock)

    @Bean
    @ConditionalOnProperty(name = ["app.session.limiter"], havingValue = "naive")
    fun naiveConcurrentLimitService(
        redis: StringRedisTemplate,
        clock: Clock,
        props: AppProperties,
    ): ConcurrentLimitService = NaiveConcurrentLimitService(redis, clock, props)
}
