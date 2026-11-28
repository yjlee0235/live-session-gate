package com.livesessiongate.domain

import java.time.Instant

data class PlaybackSession(
    val sessionId: String,
    val userId: String,
    val deviceId: String,
    val contentId: String,
    val expiresAt: Instant,
)
