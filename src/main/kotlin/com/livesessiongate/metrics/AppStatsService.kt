package com.livesessiongate.metrics

import com.livesessiongate.config.AppProperties
import org.springframework.stereotype.Service

@Service
class AppStatsService(
    private val metrics: AppMetrics,
    private val props: AppProperties,
) {
    fun snapshot(): AppStats = AppStats(
        limiter = props.session.limiter,
        cache = CacheFlags(
            l1Enabled = props.cache.l1Enabled,
            l2Enabled = props.cache.l2Enabled,
            singleFlightEnabled = props.cache.singleFlightEnabled,
            ttlJitterEnabled = props.cache.ttlJitterEnabled,
            dbQueryDelayMs = props.cache.dbQueryDelay.toMillis(),
        ),
        dbQueries = metrics.count("content.db.queries").toLong(),
        l1Hits = metrics.count("content.cache", "layer", "l1", "result", "hit").toLong(),
        l1Misses = metrics.count("content.cache", "layer", "l1", "result", "miss").toLong(),
        l2Hits = metrics.count("content.cache", "layer", "l2", "result", "hit").toLong(),
        l2Misses = metrics.count("content.cache", "layer", "l2", "result", "miss").toLong(),
        sessionsGranted = metrics.count("session.acquire", "result", "granted").toLong(),
        sessionsReused = metrics.count("session.acquire", "result", "reused").toLong(),
        sessionsDenied = metrics.count("session.acquire", "result", "denied").toLong(),
        sessionsErrors = metrics.count("session.acquire", "result", "error").toLong(),
    )
}
