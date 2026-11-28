package com.livesessiongate.session

import com.livesessiongate.domain.PlaybackSession
import java.time.Duration

data class AcquireCommand(
    val userId: String,
    val contentId: String,
    val deviceId: String,
    val limit: Int,
    val ttl: Duration,
    val sessionId: String,
)

sealed interface AcquireResult {
    val activeCount: Int

    data class Granted(val session: PlaybackSession, override val activeCount: Int) : AcquireResult
    data class Reused(val session: PlaybackSession, override val activeCount: Int) : AcquireResult
    data class Denied(val limit: Int, override val activeCount: Int) : AcquireResult
}

sealed interface HeartbeatResult {
    data class Ok(val session: PlaybackSession) : HeartbeatResult
    data object NotFound : HeartbeatResult
}

sealed interface ReleaseResult {
    data class Released(val userId: String, val sessionId: String) : ReleaseResult
    data object NotFound : ReleaseResult
}

interface ConcurrentLimitService {
    fun acquire(command: AcquireCommand): AcquireResult
    fun heartbeat(sessionId: String, ttl: Duration): HeartbeatResult
    fun release(sessionId: String): ReleaseResult
    fun listActive(userId: String): List<PlaybackSession>
    fun flush(userId: String)
}
