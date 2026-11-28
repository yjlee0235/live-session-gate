package com.livesessiongate.metrics

import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component

@Component
class AppMetrics(private val registry: MeterRegistry) {
    fun recordAcquire(result: String) {
        registry.counter("session.acquire", "result", result).increment()
    }

    fun recordHeartbeat(result: String) {
        registry.counter("session.heartbeat", "result", result).increment()
    }

    fun recordRelease(result: String) {
        registry.counter("session.release", "result", result).increment()
    }

    fun recordDbQuery() {
        registry.counter("content.db.queries").increment()
    }

    fun recordCache(layer: String, result: String) {
        registry.counter("content.cache", "layer", layer, "result", result).increment()
    }

    fun count(name: String, vararg tags: String): Double =
        registry.find(name).tags(*tags).counter()?.count() ?: 0.0
}
