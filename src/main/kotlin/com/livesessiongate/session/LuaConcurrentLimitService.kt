package com.livesessiongate.session

import com.livesessiongate.config.AppProperties
import com.livesessiongate.domain.PlaybackSession
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import java.time.Duration
import java.time.Instant

class LuaConcurrentLimitService(
    private val redis: StringRedisTemplate,
    private val acquireScript: DefaultRedisScript<List<*>>,
    private val heartbeatScript: DefaultRedisScript<List<*>>,
    private val releaseScript: DefaultRedisScript<List<*>>,
    private val pruneScript: DefaultRedisScript<List<*>>,
    private val flushScript: DefaultRedisScript<List<*>>,
    private val props: AppProperties,
) : ConcurrentLimitService {

    override fun acquire(command: AcquireCommand): AcquireResult {
        val ttlMs = command.ttl.toMillis().coerceAtLeast(1)
        val raw = redis.execute(
            acquireScript,
            listOf(
                RedisKeys.slots(command.userId),
                RedisKeys.devices(command.userId),
                RedisKeys.activity(command.userId),
                RedisKeys.session(command.userId, command.sessionId),
            ),
            ttlMs.toString(),
            command.limit.toString(),
            command.sessionId,
            command.deviceId,
            command.contentId,
            command.userId,
            policy(),
        )
        val parts = luaStrings(raw)
        val status = parts.getOrElse(0) { "DENIED" }
        val sessionId = parts.getOrElse(1) { "" }
        val activeCount = parts.getOrElse(2) { "0" }.toIntOrZero()
        val expiresAt = Instant.ofEpochMilli(parts.getOrElse(3) { "0" }.toLongOrZero())
        val evictedSessionId = parts.getOrElse(4) { "" }.ifBlank { null }
        val evictedDeviceId = parts.getOrElse(5) { "" }.ifBlank { null }
        if (status == "GRANTED" || status == "GRANTED_EVICT" || status == "REUSED") {
            // Lua 성공과 인덱스 SET 사이에 heartbeat가 오면 NOT_FOUND일 수 있다.
            redis.opsForValue().set(
                RedisKeys.sidIndex(sessionId),
                command.userId,
                Duration.ofMillis(ttlMs + 60_000),
            )
        }
        if (status == "GRANTED_EVICT" && evictedSessionId != null) {
            rememberEviction(command, evictedSessionId, evictedDeviceId, sessionId, ttlMs)
        }
        return when (status) {
            "GRANTED", "GRANTED_EVICT" -> AcquireResult.Granted(
                session(command, sessionId, expiresAt),
                activeCount,
                evictedSessionId,
                evictedDeviceId,
            )
            "REUSED" -> AcquireResult.Reused(
                PlaybackSession(sessionId, command.userId, command.deviceId, command.contentId, expiresAt),
                activeCount,
            )
            else -> AcquireResult.Denied(command.limit, activeCount)
        }
    }

    override fun heartbeat(sessionId: String, ttl: Duration): HeartbeatResult {
        redis.opsForValue().get(RedisKeys.evictedLookup(sessionId))?.let { reason ->
            return HeartbeatResult.Evicted(sessionId, reason)
        }
        val userId = redis.opsForValue().get(RedisKeys.sidIndex(sessionId))
            ?: return HeartbeatResult.NotFound
        val ttlMs = ttl.toMillis().coerceAtLeast(1)
        val raw = redis.execute(
            heartbeatScript,
            userKeys(userId, sessionId),
            ttlMs.toString(),
            sessionId,
            userId,
        )
        val parts = luaStrings(raw)
        return when (parts.getOrElse(0) { "NOT_FOUND" }) {
            "OK" -> {
                redis.opsForValue().set(RedisKeys.sidIndex(sessionId), userId, Duration.ofMillis(ttlMs + 60_000))
                HeartbeatResult.Ok(
                    PlaybackSession(
                        sessionId = parts[1],
                        userId = parts[2],
                        deviceId = parts[3],
                        contentId = parts[4],
                        expiresAt = Instant.ofEpochMilli(parts[5].toLongOrZero()),
                    ),
                )
            }
            "EVICTED" -> {
                redis.delete(RedisKeys.sidIndex(sessionId))
                HeartbeatResult.Evicted(sessionId, parts.getOrElse(2) { RedisKeys.EVICTED_REASON }.ifBlank { RedisKeys.EVICTED_REASON })
            }
            else -> {
                redis.delete(RedisKeys.sidIndex(sessionId))
                HeartbeatResult.NotFound
            }
        }
    }

    override fun release(sessionId: String): ReleaseResult {
        if (redis.opsForValue().get(RedisKeys.evictedLookup(sessionId)) != null) {
            redis.delete(RedisKeys.sidIndex(sessionId))
            return ReleaseResult.AlreadyClosed
        }
        val userId = redis.opsForValue().get(RedisKeys.sidIndex(sessionId))
            ?: return ReleaseResult.NotFound
        val raw = redis.execute(
            releaseScript,
            userKeys(userId, sessionId),
            sessionId,
            userId,
        )
        val parts = luaStrings(raw)
        redis.delete(RedisKeys.sidIndex(sessionId))
        return when (parts.getOrElse(0) { "NOT_FOUND" }) {
            "RELEASED" -> ReleaseResult.Released(userId = parts.getOrElse(2) { userId }, sessionId = parts.getOrElse(1) { sessionId })
            "ALREADY_CLOSED" -> ReleaseResult.AlreadyClosed
            else -> ReleaseResult.NotFound
        }
    }

    override fun listActive(userId: String): List<PlaybackSession> {
        forgetIndexes(prune(userId))
        val ids = redis.opsForZSet().range(RedisKeys.slots(userId), 0, -1) ?: emptySet()
        return ids.mapNotNull { loadSession(userId, it) }
    }

    override fun flush(userId: String) {
        val raw = redis.execute(
            flushScript,
            listOf(RedisKeys.slots(userId), RedisKeys.devices(userId), RedisKeys.activity(userId)),
            userId,
        )
        forgetIndexes(luaStrings(raw))
    }

    private fun prune(userId: String): List<String> {
        val raw = redis.execute(
            pruneScript,
            listOf(RedisKeys.slots(userId), RedisKeys.devices(userId), RedisKeys.activity(userId)),
            userId,
        )
        return luaStrings(raw)
    }

    private fun rememberEviction(
        command: AcquireCommand,
        evictedSessionId: String,
        evictedDeviceId: String?,
        newSessionId: String,
        ttlMs: Long,
    ) {
        redis.opsForValue().set(
            RedisKeys.evictedLookup(evictedSessionId),
            RedisKeys.EVICTED_REASON,
            Duration.ofMillis(ttlMs * 3),
        )
        redis.delete(RedisKeys.sidIndex(evictedSessionId))
        val payload = buildString {
            append("{\"sessionId\":\"").append(evictedSessionId)
            append("\",\"userId\":\"").append(command.userId)
            append("\",\"deviceId\":\"").append(evictedDeviceId.orEmpty())
            append("\",\"reason\":\"").append(RedisKeys.EVICTED_REASON)
            append("\",\"newSessionId\":\"").append(newSessionId)
            append("\"}")
        }
        // 알림이 실패해도 tombstone과 다음 heartbeat 410이 남는다.
        runCatching { redis.convertAndSend(RedisKeys.SESSION_EVICTED_CHANNEL, payload) }
    }

    private fun forgetIndexes(sessionIds: List<String>) {
        // csl:sid:{sessionId}는 세션마다 슬롯이 다르다. 한 DEL에 넣으면 Cluster가 CROSSSLOT으로 거절한다.
        sessionIds.filter { it.isNotEmpty() }.forEach { redis.delete(RedisKeys.sidIndex(it)) }
    }

    private fun userKeys(userId: String, sessionId: String) = listOf(
        RedisKeys.session(userId, sessionId),
        RedisKeys.slots(userId),
        RedisKeys.devices(userId),
        RedisKeys.activity(userId),
        RedisKeys.tombstone(userId, sessionId),
    )

    private fun loadSession(userId: String, sessionId: String): PlaybackSession? {
        val hash = redis.opsForHash<String, String>().entries(RedisKeys.session(userId, sessionId))
        if (hash.isEmpty()) return null
        val expiresAt = hash["expiresAt"]?.toLongOrNull() ?: return null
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

    private fun policy() = if (props.session.fullLimitPolicy == "evict-lru") "evict-lru" else "reject"

    private fun String.toIntOrZero() = toIntOrNull() ?: 0
    private fun String.toLongOrZero() = toLongOrNull() ?: 0L
}
