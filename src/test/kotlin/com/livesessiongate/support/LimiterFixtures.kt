package com.livesessiongate.support

import com.livesessiongate.config.AppProperties
import com.livesessiongate.config.RedisConfig
import com.livesessiongate.session.AcquireCommand
import com.livesessiongate.session.LuaConcurrentLimitService
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Duration
import java.util.UUID

fun newLuaService(
    redis: StringRedisTemplate,
    policy: String = "reject",
): LuaConcurrentLimitService {
    val scripts = RedisConfig()
    val props = AppProperties().apply { session.fullLimitPolicy = policy }
    return LuaConcurrentLimitService(
        redis = redis,
        acquireScript = scripts.acquireScript(),
        heartbeatScript = scripts.heartbeatScript(),
        releaseScript = scripts.releaseScript(),
        pruneScript = scripts.pruneScript(),
        flushScript = scripts.flushScript(),
        props = props,
    )
}

fun acquireCommand(
    userId: String = "user-limit-2",
    contentId: String = "live-kickoff",
    deviceId: String = "device-${UUID.randomUUID()}",
    limit: Int = 2,
    ttl: Duration = Duration.ofSeconds(30),
    sessionId: String = UUID.randomUUID().toString(),
) = AcquireCommand(
    userId = userId,
    contentId = contentId,
    deviceId = deviceId,
    limit = limit,
    ttl = ttl,
    sessionId = sessionId,
)
