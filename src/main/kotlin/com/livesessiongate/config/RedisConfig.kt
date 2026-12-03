package com.livesessiongate.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.io.ClassPathResource
import org.springframework.data.redis.core.script.DefaultRedisScript

@Configuration
class RedisConfig {
    @Bean
    fun acquireScript(): DefaultRedisScript<List<*>> = script("lua/acquire.lua")

    @Bean
    fun heartbeatScript(): DefaultRedisScript<List<*>> = script("lua/heartbeat.lua")

    @Bean
    fun releaseScript(): DefaultRedisScript<List<*>> = script("lua/release.lua")

    @Bean
    fun pruneScript(): DefaultRedisScript<List<*>> = script("lua/prune.lua")

    @Bean
    fun flushScript(): DefaultRedisScript<List<*>> = script("lua/flush.lua")

    private fun script(path: String): DefaultRedisScript<List<*>> {
        val s = DefaultRedisScript<List<*>>()
        s.setLocation(ClassPathResource(path))
        s.setResultType(List::class.java)
        return s
    }
}
