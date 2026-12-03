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
import org.springframework.test.context.TestPropertySource

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = ["app.session.full-limit-policy=evict-lru"])
class SessionEvictApiIntegrationTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    lateinit var rest: TestRestTemplate

    private val base get() = "http://localhost:$port"

    @BeforeEach
    fun flush() {
        rest.exchange("$base/v1/admin/sessions?userId=user-limit-1", HttpMethod.DELETE, null, Void::class.java)
    }

    @Test
    fun `evict-lru 는 발급 응답에 밀려난 세션을 담고 그 heartbeat 는 410이다`() {
        val first = rest.postForEntity(
            "$base/v1/sessions",
            json(mapOf("userId" to "user-limit-1", "contentId" to "live-kickoff", "deviceId" to "phone")),
            Map::class.java,
        )
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        val oldSession = first.body!!["sessionId"] as String

        val second = rest.postForEntity(
            "$base/v1/sessions",
            json(mapOf("userId" to "user-limit-1", "contentId" to "live-kickoff", "deviceId" to "tablet")),
            Map::class.java,
        )
        assertThat(second.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(second.body!!["evictedSessionId"]).isEqualTo(oldSession)
        assertThat(second.body!!["evictedDeviceId"]).isEqualTo("phone")

        val beat = rest.postForEntity(
            "$base/v1/sessions/$oldSession/heartbeat",
            json(mapOf("positionMs" to 1)),
            Map::class.java,
        )
        assertThat(beat.statusCode).isEqualTo(HttpStatus.GONE)
        assertThat(beat.body!!["code"]).isEqualTo("SESSION_EVICTED")
        assertThat(beat.body!!["reason"]).isEqualTo("EVICTED_LRU")

        val root = rest.getForEntity("$base/", Map::class.java)
        assertThat(root.body!!["fullLimitPolicy"]).isEqualTo("evict-lru")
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
