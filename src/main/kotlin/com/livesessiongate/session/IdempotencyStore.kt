package com.livesessiongate.session

import com.livesessiongate.api.dto.CreateSessionRequest
import com.livesessiongate.api.error.IdempotencyConflictException
import com.livesessiongate.config.AppProperties
import org.springframework.core.io.ClassPathResource
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.util.HexFormat

@Component
class IdempotencyStore(
    private val redis: StringRedisTemplate,
    private val props: AppProperties,
) {
    private val claimScript = DefaultRedisScript<Long>().apply {
        setLocation(ClassPathResource("lua/claim-idempotency.lua"))
        setResultType(Long::class.javaObjectType)
    }

    fun claim(request: CreateSessionRequest, key: String) {
        val fingerprint = digest("${request.contentId.length}:${request.contentId}${request.deviceId.length}:${request.deviceId}")
        val claimed = redis.execute(
            claimScript,
            listOf(RedisKeys.idempotency(request.userId, digest(key))),
            fingerprint,
            props.session.idempotencyTtl.toMillis().coerceAtLeast(1).toString(),
        )
        if (claimed != 1L) throw IdempotencyConflictException()
    }

    private fun digest(value: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))
}
