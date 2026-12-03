package com.livesessiongate.session

import com.livesessiongate.api.dto.CreateSessionRequest
import com.livesessiongate.api.dto.CreateSessionResponse
import com.livesessiongate.api.dto.HeartbeatRequest
import com.livesessiongate.api.dto.HeartbeatResponse
import com.livesessiongate.api.dto.SessionView
import com.livesessiongate.api.error.AccountNotFoundException
import com.livesessiongate.api.error.ConcurrentLimitExceededException
import com.livesessiongate.api.error.RedisUnavailableException
import com.livesessiongate.api.error.SessionEvictedException
import com.livesessiongate.api.error.SessionNotFoundException
import com.livesessiongate.config.AppProperties
import com.livesessiongate.content.ContentMetadataService
import com.livesessiongate.domain.ContentType
import com.livesessiongate.domain.PlaybackSession
import com.livesessiongate.metrics.AppMetrics
import com.livesessiongate.persistence.AccountRepository
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.UUID

@Service
class SessionService(
    private val accounts: AccountRepository,
    private val limiter: ConcurrentLimitService,
    private val contents: ContentMetadataService,
    private val idempotency: IdempotencyStore,
    private val props: AppProperties,
    private val metrics: AppMetrics,
) {
    fun create(request: CreateSessionRequest, idempotencyKey: String?): CreateSessionResponse {
        val account = accounts.findById(request.userId)
            .orElseThrow { AccountNotFoundException(request.userId) }
        val content = contents.get(request.contentId)
        val command = AcquireCommand(
            userId = request.userId,
            contentId = request.contentId,
            deviceId = request.deviceId,
            limit = account.plan.concurrentLimit,
            ttl = props.session.ttl,
            sessionId = UUID.randomUUID().toString(),
        )
        val result = try {
            if (!idempotencyKey.isNullOrBlank()) {
                idempotency.claim(request, idempotencyKey)
            }
            limiter.acquire(command)
        } catch (e: DataAccessException) {
            metrics.recordAcquire("error")
            throw RedisUnavailableException(e)
        }
        val heartbeat = heartbeatInterval(content.contentType)
        val response = when (result) {
            is AcquireResult.Granted -> {
                metrics.recordAcquire(if (result.evictedSessionId == null) "granted" else "granted_evict")
                toResponse(
                    result.session,
                    content.manifestUrl,
                    content.contentType.name,
                    heartbeat,
                    reused = false,
                    evictedSessionId = result.evictedSessionId,
                    evictedDeviceId = result.evictedDeviceId,
                )
            }
            is AcquireResult.Reused -> {
                metrics.recordAcquire("reused")
                toResponse(result.session, content.manifestUrl, content.contentType.name, heartbeat, reused = true)
            }
            is AcquireResult.Denied -> {
                metrics.recordAcquire("denied")
                throw ConcurrentLimitExceededException(result.limit, result.activeCount)
            }
        }
        return response
    }

    fun heartbeat(sessionId: String, request: HeartbeatRequest?): HeartbeatResponse {
        // positionMs 는 이어보기 힌트로만 받고, 본 저장은 범위 밖이다.
        val result = try {
            limiter.heartbeat(sessionId, props.session.ttl)
        } catch (e: DataAccessException) {
            metrics.recordHeartbeat("error")
            throw RedisUnavailableException(e)
        }
        return when (result) {
            is HeartbeatResult.Ok -> {
                metrics.recordHeartbeat("ok")
                HeartbeatResponse(
                    sessionId = result.session.sessionId,
                    expiresAt = result.session.expiresAt,
                    acceptedPositionMs = request?.positionMs,
                )
            }
            HeartbeatResult.NotFound -> {
                metrics.recordHeartbeat("not_found")
                throw SessionNotFoundException(sessionId)
            }
            is HeartbeatResult.Evicted -> {
                metrics.recordHeartbeat("evicted")
                throw SessionEvictedException(result.sessionId, result.reason)
            }
        }
    }

    fun release(sessionId: String) {
        val result = try {
            limiter.release(sessionId)
        } catch (e: DataAccessException) {
            metrics.recordRelease("error")
            throw RedisUnavailableException(e)
        }
        when (result) {
            is ReleaseResult.Released -> metrics.recordRelease("released")
            ReleaseResult.AlreadyClosed -> metrics.recordRelease("already_closed")
            ReleaseResult.NotFound -> {
                metrics.recordRelease("not_found")
                throw SessionNotFoundException(sessionId)
            }
        }
    }

    fun listActive(userId: String): List<SessionView> =
        limiter.listActive(userId).map { SessionView(it) }

    fun flush(userId: String) = limiter.flush(userId)

    private fun heartbeatInterval(type: ContentType): Duration =
        if (type == ContentType.LIVE) props.session.liveHeartbeatInterval else props.session.vodHeartbeatInterval

    private fun toResponse(
        session: PlaybackSession,
        manifestUrl: String,
        contentType: String,
        heartbeat: Duration,
        reused: Boolean,
        evictedSessionId: String? = null,
        evictedDeviceId: String? = null,
    ) = CreateSessionResponse(
        sessionId = session.sessionId,
        userId = session.userId,
        contentId = session.contentId,
        deviceId = session.deviceId,
        manifestUrl = manifestUrl,
        contentType = contentType,
        heartbeatIntervalSeconds = heartbeat.toSeconds(),
        expiresAt = session.expiresAt,
        reused = reused,
        evictedSessionId = evictedSessionId,
        evictedDeviceId = evictedDeviceId,
    )
}
