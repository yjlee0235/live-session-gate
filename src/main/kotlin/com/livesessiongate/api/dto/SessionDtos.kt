package com.livesessiongate.api.dto

import com.livesessiongate.domain.PlaybackSession
import jakarta.validation.constraints.NotBlank
import java.time.Instant

data class CreateSessionRequest(
    @field:NotBlank
    val userId: String,
    @field:NotBlank
    val contentId: String,
    @field:NotBlank
    val deviceId: String,
)

data class CreateSessionResponse(
    val sessionId: String,
    val userId: String,
    val contentId: String,
    val deviceId: String,
    val manifestUrl: String,
    val contentType: String,
    val heartbeatIntervalSeconds: Long,
    val expiresAt: Instant,
    val reused: Boolean,
    val evictedSessionId: String? = null,
    val evictedDeviceId: String? = null,
)

data class HeartbeatRequest(
    val positionMs: Long? = null,
)

data class HeartbeatResponse(
    val sessionId: String,
    val expiresAt: Instant,
    val acceptedPositionMs: Long?,
)

data class SessionView(
    val sessionId: String,
    val userId: String,
    val deviceId: String,
    val contentId: String,
    val expiresAt: Instant,
) {
    constructor(session: PlaybackSession) : this(
        sessionId = session.sessionId,
        userId = session.userId,
        deviceId = session.deviceId,
        contentId = session.contentId,
        expiresAt = session.expiresAt,
    )
}

data class SessionListResponse(
    val userId: String,
    val limit: Int?,
    val activeCount: Int,
    val overLimit: Boolean,
    val sessions: List<SessionView>,
)
