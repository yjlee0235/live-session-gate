package com.livesessiongate.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties(prefix = "app")
class AppProperties {
    var session: Session = Session()
    var cache: Cache = Cache()

    class Session {
        /** "lua" 또는 "naive" */
        var limiter: String = "lua"
        var ttl: Duration = Duration.ofSeconds(30)
        var liveHeartbeatInterval: Duration = Duration.ofSeconds(10)
        var vodHeartbeatInterval: Duration = Duration.ofSeconds(20)
        var idempotencyTtl: Duration = Duration.ofMinutes(5)
        var naiveRaceDelay: Duration = Duration.ofMillis(20)

        /**
         * reject: 한도가 가득이면 거절.
         * evict-lru: 가장 오래 활동이 없는 세션을 같은 Lua에서 내보내고 새 세션을 발급한다.
         * 기본값은 기존 거절 동작을 유지하는 reject.
         */
        var fullLimitPolicy: String = "reject"
    }

    class Cache {
        var l1Enabled: Boolean = true
        var l2Enabled: Boolean = true
        var singleFlightEnabled: Boolean = true
        var ttlJitterEnabled: Boolean = true
        var ttl: Duration = Duration.ofSeconds(10)
        var liveTtl: Duration = Duration.ofSeconds(8)
        var vodTtl: Duration = Duration.ofSeconds(30)
        var jitterRatio: Double = 0.3
        var dbQueryDelay: Duration = Duration.ofMillis(80)
        var l1MaxSize: Long = 10_000

        /** Pub/Sub은 at-most-once이므로 L1 만료를 L2 TTL보다 짧게 둔다. */
        var l1Ttl: Duration = Duration.ofSeconds(2)
        var l1PubsubInvalidationEnabled: Boolean = true

        /** 비어 있으면 캐시 인스턴스가 기동 시 UUID를 만든다. */
        var instanceId: String = ""

        /**
         * 저장 직전의 공유 revision 검사. L1 hit마다 Redis를 다시 읽지는 않고,
         * 놓친 Pub/Sub의 stale 상한은 l1Ttl이 맡는다.
         */
        var l1VersionCheckEnabled: Boolean = true
    }
}
