package com.livesessiongate.api

import com.livesessiongate.support.MysqlInfrastructure
import com.livesessiongate.support.RedisInfrastructure
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SessionApiIntegrationTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    lateinit var rest: TestRestTemplate

    private val base get() = "http://localhost:$port"

    @BeforeEach
    fun flush() {
        rest.exchange("$base/v1/admin/sessions?userId=user-limit-1", HttpMethod.DELETE, null, Void::class.java)
        rest.postForEntity("$base/v1/admin/cache/invalidate-all", null, Map::class.java)
    }

    @Test
    fun `재생 세션을 발급하고 한도를 넘기면 409를 반환한다`() {
        val first = rest.postForEntity(
            "$base/v1/sessions",
            json(mapOf("userId" to "user-limit-1", "contentId" to "live-kickoff", "deviceId" to "phone")),
            Map::class.java,
        )
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(first.body!!["sessionId"]).isNotNull
        assertThat(first.body!!["manifestUrl"]).isNotNull

        val second = rest.postForEntity(
            "$base/v1/sessions",
            json(mapOf("userId" to "user-limit-1", "contentId" to "live-kickoff", "deviceId" to "tablet")),
            Map::class.java,
        )
        assertThat(second.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(second.body!!["code"]).isEqualTo("CONCURRENT_LIMIT_EXCEEDED")

        val listed = rest.getForEntity("$base/v1/admin/sessions?userId=user-limit-1", Map::class.java)
        assertThat(listed.body!!["activeCount"]).isEqualTo(1)
        assertThat(listed.body!!["overLimit"]).isEqualTo(false)
    }

    @Test
    fun `같은 Idempotency-Key 는 슬롯을 추가하지 않고 같은 세션을 돌려준다`() {
        val headers = HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
            set("Idempotency-Key", "retry-1")
        }
        val body = mapOf("userId" to "user-limit-1", "contentId" to "live-kickoff", "deviceId" to "tv")
        val first = rest.postForEntity("$base/v1/sessions", HttpEntity(body, headers), Map::class.java)
        val second = rest.postForEntity("$base/v1/sessions", HttpEntity(body, headers), Map::class.java)
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(second.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(second.body!!["sessionId"]).isEqualTo(first.body!!["sessionId"])
        val listed = rest.getForEntity("$base/v1/admin/sessions?userId=user-limit-1", Map::class.java)
        assertThat(listed.body!!["activeCount"]).isEqualTo(1)
    }

    @Test
    fun `같은 Idempotency-Key에 다른 요청을 보내면 409를 반환한다`() {
        val headers = HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
            set("Idempotency-Key", "different-request")
        }
        val body = mapOf("userId" to "user-limit-1", "contentId" to "live-kickoff", "deviceId" to "phone")
        val first = rest.postForEntity("$base/v1/sessions", HttpEntity(body, headers), Map::class.java)
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        val changed = body + ("deviceId" to "tv")
        val second = rest.postForEntity("$base/v1/sessions", HttpEntity(changed, headers), Map::class.java)
        assertThat(second.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(second.body!!["code"]).isEqualTo("IDEMPOTENCY_KEY_CONFLICT")
    }

    @Test
    fun `하트비트와 종료가 동작한다`() {
        val created = rest.postForEntity(
            "$base/v1/sessions",
            json(mapOf("userId" to "user-limit-1", "contentId" to "live-kickoff", "deviceId" to "phone")),
            Map::class.java,
        )
        val sessionId = created.body!!["sessionId"]
        val beat = rest.postForEntity(
            "$base/v1/sessions/$sessionId/heartbeat",
            json(mapOf("positionMs" to 1_000)),
            Map::class.java,
        )
        assertThat(beat.statusCode).isEqualTo(HttpStatus.OK)
        val deleted = rest.exchange("$base/v1/sessions/$sessionId", HttpMethod.DELETE, null, Void::class.java)
        assertThat(deleted.statusCode).isEqualTo(HttpStatus.NO_CONTENT)
    }

    @Test
    fun `콘텐츠 메타 조회와 prewarm, 통계 API가 동작한다`() {
        val meta = rest.getForEntity("$base/v1/contents/live-kickoff", Map::class.java)
        assertThat(meta.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(meta.body!!["contentType"]).isEqualTo("LIVE")
        val prewarm = rest.postForEntity("$base/v1/admin/cache/prewarm?contentId=live-kickoff", null, Map::class.java)
        assertThat(prewarm.statusCode).isEqualTo(HttpStatus.OK)
        val stats = rest.getForEntity("$base/v1/admin/stats", Map::class.java)
        assertThat(stats.body!!["limiter"]).isEqualTo("lua")
        assertThat((stats.body!!["dbQueries"] as Number).toLong()).isGreaterThanOrEqualTo(1)
    }

    private fun json(body: Any): HttpEntity<Any> {
        val headers = HttpHeaders()
        headers.contentType = MediaType.APPLICATION_JSON
        return HttpEntity(body, headers)
    }

    companion object {
        private val redis = RedisInfrastructure.handle
        private val mysql = MysqlInfrastructure.container

        @JvmStatic
        @DynamicPropertySource
        fun infraProps(registry: DynamicPropertyRegistry) {
            registry.add("spring.data.redis.host") { redis.host }
            registry.add("spring.data.redis.port") { redis.port }
            registry.add("spring.datasource.url") { mysql.jdbcUrl }
            registry.add("spring.datasource.username") { mysql.username }
            registry.add("spring.datasource.password") { mysql.password }
            registry.add("spring.datasource.driver-class-name") { "com.mysql.cj.jdbc.Driver" }
        }
    }
}
