package com.livesessiongate.session

import com.livesessiongate.api.dto.CreateSessionRequest
import com.livesessiongate.api.error.IdempotencyConflictException
import com.livesessiongate.api.error.RedisUnavailableException
import com.livesessiongate.config.AppProperties
import com.livesessiongate.content.ContentMetadataService
import com.livesessiongate.domain.ContentMetadata
import com.livesessiongate.domain.ContentType
import com.livesessiongate.metrics.AppMetrics
import com.livesessiongate.persistence.AccountEntity
import com.livesessiongate.persistence.AccountRepository
import com.livesessiongate.persistence.PlanEntity
import com.livesessiongate.support.RedisInfrastructure
import com.livesessiongate.support.newLuaService
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.redis.RedisConnectionFailureException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Optional
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SessionServiceTest {
    private val infrastructure = RedisInfrastructure.handle
    private val request = CreateSessionRequest("user-limit-2", "live-kickoff", "phone")
    private lateinit var props: AppProperties
    private lateinit var accounts: AccountRepository
    private lateinit var contents: ContentMetadataService
    private lateinit var limiter: LuaConcurrentLimitService
    private lateinit var idempotency: IdempotencyStore
    private lateinit var service: SessionService
    private var now = Instant.parse("2030-01-01T00:00:00Z")

    @BeforeEach
    fun setUp() {
        val redis = infrastructure.newTemplate()
        infrastructure.flush(redis)
        props = AppProperties()
        accounts = mock(AccountRepository::class.java)
        contents = mock(ContentMetadataService::class.java)
        `when`(accounts.findById(request.userId)).thenReturn(
            Optional.of(AccountEntity(id = request.userId, plan = PlanEntity(concurrentLimit = 2))),
        )
        listOf("live-kickoff", "vod-sample").forEach { contentId ->
            `when`(contents.get(contentId)).thenReturn(
                ContentMetadata(contentId, contentId, ContentType.LIVE, "https://example.com/$contentId.m3u8", null),
            )
        }
        now = Instant.parse("2030-01-01T00:00:00Z")
        val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = now
        }
        limiter = newLuaService(redis, clock)
        idempotency = IdempotencyStore(redis, props)
        service = newService()
    }

    @Test
    fun `같은 키는 활성 세션을 재사용하고 현재 만료 시각을 반환한다`() {
        val first = service.create(request, "retry")
        now = now.plusSeconds(5)
        val second = service.create(request, "retry")
        assertThat(second.sessionId).isEqualTo(first.sessionId)
        assertThat(second.reused).isTrue()
        assertThat(second.expiresAt).isAfter(first.expiresAt)
        assertThat(service.listActive(request.userId)).hasSize(1)
    }

    @Test
    fun `종료 후 같은 키로 재시도하면 새 세션을 발급한다`() {
        val first = service.create(request, "retry")
        service.release(first.sessionId)
        val second = service.create(request, "retry")
        assertThat(second.sessionId).isNotEqualTo(first.sessionId)
        assertThat(second.reused).isFalse()
        assertThat(service.listActive(request.userId)).hasSize(1)
    }

    @Test
    fun `TTL 만료 후 같은 키로 재시도하면 만료 응답 대신 새 세션을 발급한다`() {
        val first = service.create(request, "retry")
        now = first.expiresAt.plusMillis(1)
        val second = service.create(request, "retry")
        assertThat(second.sessionId).isNotEqualTo(first.sessionId)
        assertThat(second.expiresAt).isAfter(now)
        assertThat(service.listActive(request.userId)).hasSize(1)
    }

    @Test
    fun `같은 키를 다른 기기나 콘텐츠에 재사용하면 충돌이다`() {
        service.create(request, "retry")
        listOf(request.copy(deviceId = "tv"), request.copy(contentId = "vod-sample")).forEach { changed ->
            assertThatThrownBy { service.create(changed, "retry") }
                .isInstanceOf(IdempotencyConflictException::class.java)
        }
        assertThat(service.listActive(request.userId)).hasSize(1)
    }

    @Test
    @Timeout(20)
    fun `같은 키로 동시에 재시도해도 한 세션만 발급한다`() {
        val threads = 24
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (1..threads).map {
                pool.submit<com.livesessiongate.api.dto.CreateSessionResponse> {
                    barrier.await(10, TimeUnit.SECONDS)
                    service.create(request, "retry")
                }
            }
            val responses = futures.map { it.get(15, TimeUnit.SECONDS) }
            assertThat(responses.map { it.sessionId }.distinct()).hasSize(1)
            assertThat(responses.count { !it.reused }).isEqualTo(1)
            assertThat(service.listActive(request.userId)).hasSize(1)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @Timeout(20)
    fun `같은 키의 서로 다른 동시 요청은 한 본문만 승인한다`() {
        val threads = 16
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (0 until threads).map { index ->
                pool.submit<String?> {
                    barrier.await(10, TimeUnit.SECONDS)
                    try {
                        val deviceId = if (index % 2 == 0) "phone" else "tv"
                        service.create(request.copy(deviceId = deviceId), "contended-key").deviceId
                    } catch (_: IdempotencyConflictException) {
                        null
                    }
                }
            }
            val accepted = futures.mapNotNull { it.get(15, TimeUnit.SECONDS) }
            assertThat(accepted).hasSize(threads / 2)
            assertThat(accepted.distinct()).hasSize(1)
            assertThat(service.listActive(request.userId)).hasSize(1)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `같은 기기에서 콘텐츠를 바꾸면 슬롯과 응답 콘텐츠가 함께 갱신된다`() {
        val first = service.create(request, "first-content")
        val changed = request.copy(contentId = "vod-sample")
        val second = service.create(changed, "next-content")
        assertThat(second.sessionId).isEqualTo(first.sessionId)
        assertThat(second.contentId).isEqualTo(changed.contentId)
        assertThat(second.manifestUrl).endsWith("/vod-sample.m3u8")
        assertThat(service.listActive(request.userId).single().contentId).isEqualTo(changed.contentId)
        val retried = service.create(request, "first-content")
        assertThat(retried.contentId).isEqualTo(request.contentId)
        assertThat(retried.manifestUrl).endsWith("/live-kickoff.m3u8")
        assertThat(service.listActive(request.userId).single().contentId).isEqualTo(retried.contentId)
    }

    @Test
    fun `멱등성 저장소 장애도 503 예외로 바꾸고 슬롯을 발급하지 않는다`() {
        val unavailable = mock(IdempotencyStore::class.java)
        doThrow(RedisConnectionFailureException("offline")).`when`(unavailable).claim(request, "retry")
        val unusedLimiter = mock(ConcurrentLimitService::class.java)
        val failingService = SessionService(
            accounts, unusedLimiter, contents, unavailable, props, AppMetrics(SimpleMeterRegistry()),
        )
        assertThatThrownBy { failingService.create(request, "retry") }
            .isInstanceOf(RedisUnavailableException::class.java)
        verifyNoInteractions(unusedLimiter)
    }

    private fun newService(): SessionService = SessionService(
        accounts, limiter, contents, idempotency, props, AppMetrics(SimpleMeterRegistry()),
    )
}
