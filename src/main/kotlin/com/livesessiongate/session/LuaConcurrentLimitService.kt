package com.livesessiongate.session

import com.livesessiongate.domain.PlaybackSession
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import java.time.Clock
import java.time.Duration
import java.time.Instant

class LuaConcurrentLimitService(
    private val redis: StringRedisTemplate,
    private val acquireScript: DefaultRedisScript<List<*>>,
    private val heartbeatScript: DefaultRedisScript<List<*>>,
    private val releaseScript: DefaultRedisScript<List<*>>,
    private val clock: Clock,
) : ConcurrentLimitService {

    override fun acquire(command: AcquireCommand): AcquireResult {
        val now = clock.millis()
        val ttlMs = command.ttl.toMillis().coerceAtLeast(1)
        val expiry = now + ttlMs
        val keys = listOf(
            RedisKeys.slots(command.userId),
            RedisKeys.devices(command.userId),
            RedisKeys.session(command.sessionId),
        )
        val raw = redis.execute(
            acquireScript,
            keys,
            now.toString(),
            expiry.toString(),
            command.limit.toString(),
            command.sessionId,
            command.deviceId,
            command.contentId,
            command.userId,
            ttlMs.toString(),
            RedisKeys.SESSION_PREFIX,
        )
        val parts = luaStrings(raw)
        val status = parts.getOrElse(0) { "DENIED" }
        val sessionId = parts.getOrElse(1) { "" }
        val activeCount = parts.getOrElse(2) { "0" }.toInt()
        val expiresAt = Instant.ofEpochMilli(parts.getOrElse(3) { "0" }.toLong())
        return when (status) {
            "GRANTED" -> AcquireResult.Granted(session(command, sessionId, expiresAt), activeCount)
            "REUSED" -> AcquireResult.Reused(
                PlaybackSession(sessionId, command.userId, command.deviceId, command.contentId, expiresAt),
                activeCount,
            )
            else -> AcquireResult.Denied(command.limit, activeCount)
        }
    }

    override fun heartbeat(sessionId: String, ttl: Duration): HeartbeatResult {
        val now = clock.millis()
        val ttlMs = ttl.toMillis().coerceAtLeast(1)
        val expiry = now + ttlMs
        val raw = redis.execute(
            heartbeatScript,
            listOf(RedisKeys.session(sessionId)),
            now.toString(),
            expiry.toString(),
            ttlMs.toString(),
            sessionId,
            RedisKeys.SESSION_PREFIX,
            RedisKeys.USER_PREFIX,
            RedisKeys.SLOTS_SUFFIX,
            RedisKeys.DEVICES_SUFFIX,
        )
        val parts = luaStrings(raw)
        if (parts.getOrElse(0) { "NOT_FOUND" } != "OK") {
            return HeartbeatResult.NotFound
        }
        return HeartbeatResult.Ok(
            PlaybackSession(
                sessionId = parts[1],
                userId = parts[2],
                deviceId = parts[3],
                contentId = parts[4],
                expiresAt = Instant.ofEpochMilli(parts[5].toLong()),
            ),
        )
    }

    override fun release(sessionId: String): ReleaseResult {
        val raw = redis.execute(
            releaseScript,
            listOf(RedisKeys.session(sessionId)),
            sessionId,
            RedisKeys.USER_PREFIX,
            RedisKeys.SLOTS_SUFFIX,
            RedisKeys.DEVICES_SUFFIX,
        )
        val parts = luaStrings(raw)
        return if (parts.getOrElse(0) { "NOT_FOUND" } == "RELEASED") {
            ReleaseResult.Released(userId = parts.getOrElse(2) { "" }, sessionId = parts[1])
        } else {
            ReleaseResult.NotFound
        }
    }

    override fun listActive(userId: String): List<PlaybackSession> {
        val ids = redis.opsForZSet().rangeByScore(RedisKeys.slots(userId), clock.millis().toDouble(), Double.POSITIVE_INFINITY)
            ?: emptySet()
        return ids.mapNotNull { loadSession(it) }
    }

    override fun flush(userId: String) {
        val ids = redis.opsForZSet().range(RedisKeys.slots(userId), 0, -1) ?: emptySet()
        ids.forEach { redis.delete(RedisKeys.session(it)) }
        redis.delete(listOf(RedisKeys.slots(userId), RedisKeys.devices(userId)))
    }

    private fun loadSession(sessionId: String): PlaybackSession? {
        val hash = redis.opsForHash<String, String>().entries(RedisKeys.session(sessionId))
        if (hash.isEmpty()) return null
        val expiresAt = hash["expiresAt"]?.toLongOrNull() ?: return null
        if (expiresAt <= clock.millis()) return null
        return PlaybackSession(
            sessionId = sessionId,
            userId = hash["userId"] ?: return null,
            deviceId = hash["deviceId"] ?: return null,
            contentId = hash["contentId"] ?: return null,
            expiresAt = Instant.ofEpochMilli(expiresAt),
        )
    }

    private fun session(command: AcquireCommand, sessionId: String, expiresAt: Instant) =
        PlaybackSession(sessionId, command.userId, command.deviceId, command.contentId, expiresAt)
}
