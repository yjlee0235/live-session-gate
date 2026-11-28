package com.livesessiongate.content

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * 같은 키의 로더가 동시에 여러 번 실행되지 않게 한 요청만 원본을 조회하고
 * 나머지는 그 결과를 기다린다. 캐시 스탬피드 방지의 핵심.
 */
class SingleFlight<K, V> {
    private val inflight = ConcurrentHashMap<K, CompletableFuture<V>>()

    fun execute(key: K, loader: () -> V): V {
        val created = CompletableFuture<V>()
        val existing = inflight.putIfAbsent(key, created)
        if (existing != null) {
            return existing.join()
        }
        return try {
            val value = loader()
            created.complete(value)
            value
        } catch (e: Throwable) {
            created.completeExceptionally(e)
            throw e
        } finally {
            inflight.remove(key, created)
        }
    }

    fun inFlightCount(): Int = inflight.size
}
