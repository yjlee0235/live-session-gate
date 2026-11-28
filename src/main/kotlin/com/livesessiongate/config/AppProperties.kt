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
    }
}
