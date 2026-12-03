package com.livesessiongate.metrics

data class CacheFlags(
    val l1Enabled: Boolean,
    val l2Enabled: Boolean,
    val singleFlightEnabled: Boolean,
    val ttlJitterEnabled: Boolean,
    val dbQueryDelayMs: Long,
    val l1PubsubInvalidationEnabled: Boolean,
    val l1TtlMs: Long,
    val l1VersionCheckEnabled: Boolean,
)

data class AppStats(
    val limiter: String,
    val fullLimitPolicy: String,
    val cache: CacheFlags,
    val dbQueries: Long,
    val l1Hits: Long,
    val l1Misses: Long,
    val l2Hits: Long,
    val l2Misses: Long,
    val sessionsGranted: Long,
    val sessionsEvicted: Long,
    val sessionsReused: Long,
    val sessionsDenied: Long,
    val sessionsErrors: Long,
)
