package com.livesessiongate.content

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SingleFlightTest {
    @Test
    @Timeout(10)
    fun `같은 키로 동시에 들어오면 로더는 한 번만 실행된다`() {
        val flight = SingleFlight<String, String>()
        val loads = AtomicInteger()
        val results = ConcurrentLinkedQueue<String>()
        val threads = 32
        val barrier = CyclicBarrier(threads)
        val done = CountDownLatch(threads)
        val pool = Executors.newFixedThreadPool(threads)
        repeat(threads) {
            pool.submit {
                try {
                    barrier.await(5, TimeUnit.SECONDS)
                    results.add(
                        flight.execute("live-kickoff") {
                            loads.incrementAndGet()
                            Thread.sleep(80)
                            "meta"
                        },
                    )
                } finally {
                    done.countDown()
                }
            }
        }
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue()
        pool.shutdown()
        assertThat(loads.get()).isEqualTo(1)
        assertThat(results).hasSize(threads).allMatch { it == "meta" }
    }

    @Test
    @Timeout(10)
    fun `서로 다른 키는 로더가 각각 실행된다`() {
        val flight = SingleFlight<String, String>()
        val loads = AtomicInteger()
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val f1 = pool.submit<String> {
            barrier.await()
            flight.execute("a") {
                loads.incrementAndGet()
                Thread.sleep(30)
                "A"
            }
        }
        val f2 = pool.submit<String> {
            barrier.await()
            flight.execute("b") {
                loads.incrementAndGet()
                Thread.sleep(30)
                "B"
            }
        }
        assertThat(f1.get()).isEqualTo("A")
        assertThat(f2.get()).isEqualTo("B")
        assertThat(loads.get()).isEqualTo(2)
        pool.shutdown()
    }
}
