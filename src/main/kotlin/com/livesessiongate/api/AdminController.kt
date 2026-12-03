package com.livesessiongate.api

import com.livesessiongate.api.dto.SessionListResponse
import com.livesessiongate.config.AppProperties
import com.livesessiongate.content.ContentMetadataService
import com.livesessiongate.domain.ContentMetadata
import com.livesessiongate.metrics.AppStats
import com.livesessiongate.metrics.AppStatsService
import com.livesessiongate.persistence.AccountRepository
import com.livesessiongate.session.SessionService
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

data class AppInfo(
    val name: String,
    val limiter: String,
    val fullLimitPolicy: String,
    val virtualThreads: Boolean,
    val cache: Map<String, Any>,
)

@RestController
class AdminController(
    private val sessions: SessionService,
    private val contents: ContentMetadataService,
    private val accounts: AccountRepository,
    private val stats: AppStatsService,
    private val props: AppProperties,
    @Value("\${spring.threads.virtual.enabled:false}") private val virtualThreads: Boolean,
) {
    @GetMapping("/")
    fun root(): AppInfo = AppInfo(
        name = "live-session-gate",
        limiter = props.session.limiter,
        fullLimitPolicy = props.session.fullLimitPolicy,
        virtualThreads = virtualThreads,
        cache = mapOf(
            "l1Enabled" to props.cache.l1Enabled,
            "l2Enabled" to props.cache.l2Enabled,
            "singleFlightEnabled" to props.cache.singleFlightEnabled,
            "ttlJitterEnabled" to props.cache.ttlJitterEnabled,
            "dbQueryDelayMs" to props.cache.dbQueryDelay.toMillis(),
            "l1PubsubInvalidationEnabled" to props.cache.l1PubsubInvalidationEnabled,
            "l1TtlMs" to props.cache.l1Ttl.toMillis(),
            "l1VersionCheckEnabled" to props.cache.l1VersionCheckEnabled,
        ),
    )

    @GetMapping("/v1/admin/stats")
    fun stats(): AppStats = stats.snapshot()

    @GetMapping("/v1/admin/sessions")
    fun listSessions(@RequestParam userId: String): SessionListResponse {
        val list = sessions.listActive(userId)
        val limit = accounts.findById(userId).map { it.plan.concurrentLimit }.orElse(null)
        val over = limit != null && list.size > limit
        return SessionListResponse(
            userId = userId,
            limit = limit,
            activeCount = list.size,
            overLimit = over,
            sessions = list,
        )
    }

    @DeleteMapping("/v1/admin/sessions")
    fun flushSessions(@RequestParam userId: String): ResponseEntity<Void> {
        sessions.flush(userId)
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/v1/admin/cache/invalidate")
    fun invalidate(@RequestParam contentId: String): Map<String, String> {
        contents.invalidate(contentId)
        return mapOf("status" to "invalidated", "contentId" to contentId)
    }

    @PostMapping("/v1/admin/cache/invalidate-all")
    fun invalidateAll(): Map<String, String> {
        contents.invalidateAll()
        return mapOf("status" to "invalidated-all")
    }

    @PostMapping("/v1/admin/cache/prewarm")
    fun prewarm(@RequestParam contentId: String): ContentMetadata = contents.prewarm(contentId)
}
