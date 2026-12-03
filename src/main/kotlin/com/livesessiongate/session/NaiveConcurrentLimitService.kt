package com.livesessiongate.session

import com.livesessiongate.config.AppProperties
import com.livesessiongate.domain.PlaybackSession
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * 의도적으로 비원자적인 한도 검사.
 * 활성 세션 수를 읽은 뒤, 별도 명령으로 슬롯을 추가한다.
 * 그 사이에 다른 요청이 같은 검사를 통과하면 한도를 넘긴다.
 */
class NaiveConcurrentLimitService(
    private val redis: StringRedisTemplate,
    private val clock: Clock,
    private val props: AppProperties,
) : ConcurrentLimitService {

    override fun acquire(command: AcquireCommand): AcquireResult {
        pruneExpired(command.userId)

        val existingSid = redis.opsForHash<String, String>().get(RedisKeys.devices(command.userId), command.deviceId)
        if (existingSid != null) {
            val existing = loadSession(existingSid)
            if (existing != null) {
                val expiry = clock.millis() + command.ttl.toMillis()
                writeSession(existing.copy(contentId = command.contentId, expiresAt = Instant.ofEpochMilli(expiry)), command.ttl)
                return AcquireResult.Reused(loadSession(existingSid) ?: existing, countActive(command.userId))
            }
        }

        // 레이스 윈도우: 이 구간에서 다른 스레드/인스턴스도 count < limit 을 볼 수 있다.
        val current = countActive(command.userId)
        val delay = props.session.naiveRaceDelay
        if (!delay.isZero && !delay.isNegative) {
            Thread.sleep(delay.toMillis())
        }
        if (current >= command.limit) {
            return AcquireResult.Denied(command.limit, current)
        }

        val expiry = clock.millis() + command.ttl.toMillis()
        val session = PlaybackSession(
            sessionId = command.sessionId,
            userId = command.userId,
            deviceId = command.deviceId,
            contentId = command.contentId,
            expiresAt = Instant.ofEpochMilli(expiry),
        )
        writeSession(session, command.ttl)
        return AcquireResult.Granted(session, countActive(command.userId))
    }

    override fun heartbeat(sessionId: String, ttl: Duration): HeartbeatResult {
        val current = loadSession(sessionId) ?: return HeartbeatResult.NotFound
        val updated = current.copy(expiresAt = Instant.ofEpochMilli(clock.millis() + ttl.toMillis()))
        writeSession(updated, ttl)
        return HeartbeatResult.Ok(updated)
    }

    override fun release(sessionId: String): ReleaseResult {
        val current = loadSession(sessionId) ?: run {
            // 만료된 메타가 남아 있을 수 있어 키만 보고 지운다.
            val userId = redis.opsForValue().get(RedisKeys.sidIndex(sessionId))
            val hash = if (userId.isNullOrBlank()) {
                emptyMap()
            } else {
                redis.opsForHash<String, String>().entries(RedisKeys.session(userId, sessionId))
            }
            if (hash.isEmpty()) return ReleaseResult.NotFound
            deleteSession(hash["userId"] ?: "", sessionId, hash["deviceId"])
            return ReleaseResult.Released(hash["userId"] ?: "", sessionId)
        }
        deleteSession(current.userId, sessionId, current.deviceId)
        return ReleaseResult.Released(current.userId, sessionId)
    }

    override fun listActive(userId: String): List<PlaybackSession> {
        pruneExpired(userId)
        val ids = redis.opsForZSet().rangeByScore(RedisKeys.slots(userId), clock.millis().toDouble(), Double.POSITIVE_INFINITY)
            ?: emptySet()
        return ids.mapNotNull { loadSession(it) }
    }

    override fun flush(userId: String) {
        val ids = redis.opsForZSet().range(RedisKeys.slots(userId), 0, -1) ?: emptySet()
        ids.forEach { sid ->
            val deviceId = redis.opsForHash<String, String>().get(RedisKeys.session(userId, sid), "deviceId")
            deleteSession(userId, sid, deviceId)
        }
        redis.delete(listOf(RedisKeys.slots(userId), RedisKeys.devices(userId)))
    }

    private fun writeSession(session: PlaybackSession, ttl: Duration) {
        val ttlMs = ttl.toMillis().coerceAtLeast(1)
        redis.opsForZSet().add(RedisKeys.slots(session.userId), session.sessionId, session.expiresAt.toEpochMilli().toDouble())
        redis.opsForValue().set(
            RedisKeys.sidIndex(session.sessionId),
            session.userId,
            Duration.ofMillis(ttlMs + 60_000),
        )
        redis.opsForHash<String, String>().putAll(
            RedisKeys.session(session.userId, session.sessionId),
            mapOf(
                "userId" to session.userId,
                "deviceId" to session.deviceId,
                "contentId" to session.contentId,
                "expiresAt" to session.expiresAt.toEpochMilli().toString(),
            ),
        )
        redis.opsForHash<String, String>().put(RedisKeys.devices(session.userId), session.deviceId, session.sessionId)
        redis.expire(RedisKeys.session(session.userId, session.sessionId), Duration.ofMillis(ttlMs))
        redis.expire(RedisKeys.slots(session.userId), Duration.ofMillis(ttlMs + 60_000))
        redis.expire(RedisKeys.devices(session.userId), Duration.ofMillis(ttlMs + 60_000))
    }

    private fun deleteSession(userId: String, sessionId: String, deviceId: String?) {
        if (userId.isNotBlank()) {
            redis.opsForZSet().remove(RedisKeys.slots(userId), sessionId)
            if (!deviceId.isNullOrBlank()) {
                val current = redis.opsForHash<String, String>().get(RedisKeys.devices(userId), deviceId)
                if (current == sessionId) {
                    redis.opsForHash<String, String>().delete(RedisKeys.devices(userId), deviceId)
                }
            }
        }
        redis.delete(RedisKeys.sidIndex(sessionId))
        if (userId.isNotBlank()) redis.delete(RedisKeys.session(userId, sessionId))
    }

    private fun countActive(userId: String): Int =
        (redis.opsForZSet().count(RedisKeys.slots(userId), clock.millis().toDouble(), Double.POSITIVE_INFINITY) ?: 0L).toInt()

    private fun pruneExpired(userId: String) {
        val now = clock.millis()
        val expired = redis.opsForZSet().rangeByScore(RedisKeys.slots(userId), Double.NEGATIVE_INFINITY, now.toDouble())
            ?: emptySet()
        expired.forEach { sid ->
            val deviceId = redis.opsForHash<String, String>().get(RedisKeys.session(userId, sid), "deviceId")
            deleteSession(userId, sid, deviceId)
        }
        redis.opsForZSet().removeRangeByScore(RedisKeys.slots(userId), Double.NEGATIVE_INFINITY, now.toDouble())
    }

    private fun loadSession(sessionId: String): PlaybackSession? {
        val userId = redis.opsForValue().get(RedisKeys.sidIndex(sessionId)) ?: return null
        val hash = redis.opsForHash<String, String>().entries(RedisKeys.session(userId, sessionId))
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
}
