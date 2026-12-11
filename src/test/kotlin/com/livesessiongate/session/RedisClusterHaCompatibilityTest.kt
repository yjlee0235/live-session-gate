package com.livesessiongate.session

import com.livesessiongate.support.RedisClusterHandle
import com.livesessiongate.support.RedisClusterInfrastructure
import com.livesessiongate.support.acquireCommand
import com.livesessiongate.support.newClusterCacheApp
import com.livesessiongate.support.newLuaService
import com.livesessiongate.support.testContentMetadata
import io.lettuce.core.cluster.SlotHash
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@Timeout(240)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class RedisClusterHaCompatibilityTest {
    private lateinit var cluster: RedisClusterHandle

    @BeforeAll
    fun startCluster() {
        cluster = RedisClusterInfrastructure.start(replicasPerMaster = 1)
    }

    @AfterAll
    fun stopCluster() {
        if (::cluster.isInitialized) cluster.close()
    }

    @Test
    @Order(1)
    fun `레플리카 페일오버 중에도 heartbeat가 논리 오류 없이 복구되고 캐시 무효화가 동작한다`() {
        val service = newLuaService(cluster.newTemplate())
        val before = cluster.clusterNodes()
        val revisionSlot = cluster.keySlot("csl:cache:content:revision")
        val master = cluster.masterOwning(revisionSlot, before)
        val userId = generateSequence(0) { it + 1 }
            .map { "ha-failover-user-$it" }
            .first { master.owns(SlotHash.getSlot(RedisKeys.slots(it))) }
        val acquired = service.acquire(
            acquireCommand(userId = userId, deviceId = "phone", limit = 2, ttl = Duration.ofSeconds(30)),
        ) as AcquireResult.Granted

        val replica = cluster.replicaOf(master, before)
        val masterNode = cluster.nodeName(master.port)
        val replicaNode = cluster.nodeName(replica.port)
        assertThat(cluster.role(masterNode)).isEqualTo("master")
        assertThat(cluster.role(replicaNode)).isIn("slave", "replica")
        await().atMost(Duration.ofSeconds(10)).until {
            val replication = cluster.exec(replicaNode, "info", "replication")
            replication.contains("master_link_status:up") &&
                !replication.contains("master_sync_in_progress:1") &&
                replicationOffset(replication, "slave_repl_offset") == replicationOffset(replication, "master_repl_offset")
        }

        val appA = newClusterCacheApp(cluster, "ha-cache-a")
        val appB = newClusterCacheApp(cluster, "ha-cache-b")
        try {
            val live = testContentMetadata("live-ha-failover", "old")
            appA.cache.getOrLoad(live.contentId) { live }
            appB.cache.getOrLoad(live.contentId) { error("공유 캐시에 있어야 한다") }

            val probeAttempts = AtomicInteger()
            val probeErrors = AtomicInteger()
            val wrongHeartbeats = AtomicInteger()
            val acquireProbeAttempts = AtomicInteger()
            val acquireProbeErrors = AtomicInteger()
            val wrongAcquires = AtomicInteger()
            val invalidationProbeAttempts = AtomicInteger()
            val invalidationProbeErrors = AtomicInteger()
            val stopProbe = AtomicBoolean(false)
            val heartbeatProbe = thread(start = true, isDaemon = true, name = "failover-heartbeat-probe") {
                while (!stopProbe.get()) {
                    probeAttempts.incrementAndGet()
                    try {
                        if (service.heartbeat(acquired.session.sessionId, Duration.ofSeconds(30)) !is HeartbeatResult.Ok) {
                            wrongHeartbeats.incrementAndGet()
                        }
                    } catch (_: Exception) {
                        probeErrors.incrementAndGet()
                    }
                    Thread.sleep(1)
                }
            }
            val acquireProbe = thread(start = true, isDaemon = true, name = "failover-acquire-probe") {
                var sequence = 0
                while (!stopProbe.get()) {
                    sequence += 1
                    acquireProbeAttempts.incrementAndGet()
                    try {
                        val result = service.acquire(
                            acquireCommand(userId = userId, deviceId = "probe-$sequence", limit = 100, ttl = Duration.ofSeconds(30)),
                        )
                        if (result is AcquireResult.Granted) {
                            if (service.release(result.session.sessionId) !is ReleaseResult.Released) {
                                wrongAcquires.incrementAndGet()
                            }
                        } else {
                            wrongAcquires.incrementAndGet()
                        }
                    } catch (_: Exception) {
                        acquireProbeErrors.incrementAndGet()
                    }
                    Thread.sleep(1)
                }
            }
            val invalidationProbe = thread(start = true, isDaemon = true, name = "failover-cache-invalidation-probe") {
                while (!stopProbe.get()) {
                    invalidationProbeAttempts.incrementAndGet()
                    try {
                        appA.cache.invalidate(live.contentId)
                    } catch (_: Exception) {
                        invalidationProbeErrors.incrementAndGet()
                    }
                    Thread.sleep(1)
                }
            }

            cluster.manualFailover(replica)
            await().atMost(Duration.ofSeconds(20)).until {
                cluster.role(replicaNode) == "master" && cluster.role(masterNode) in setOf("slave", "replica")
            }
            stopProbe.set(true)
            heartbeatProbe.join(5_000)
            acquireProbe.join(5_000)
            invalidationProbe.join(5_000)
            cluster.waitUntilClusterOk()
            println("failover heartbeat probe attempts=${probeAttempts.get()}, transientErrors=${probeErrors.get()}, wrongResults=${wrongHeartbeats.get()}")
            println("failover acquire probe attempts=${acquireProbeAttempts.get()}, transientErrors=${acquireProbeErrors.get()}, wrongResults=${wrongAcquires.get()}")
            println("failover invalidation probe attempts=${invalidationProbeAttempts.get()}, transientErrors=${invalidationProbeErrors.get()}")
            assertThat(probeAttempts.get()).isGreaterThan(0)
            assertThat(acquireProbeAttempts.get()).isGreaterThan(0)
            assertThat(invalidationProbeAttempts.get()).isGreaterThan(0)
            assertThat(wrongHeartbeats.get()).isZero()
            assertThat(wrongAcquires.get()).isZero()

            await().atMost(Duration.ofSeconds(20)).ignoreExceptions().untilAsserted {
                assertThat(service.heartbeat(acquired.session.sessionId, Duration.ofSeconds(30)))
                    .isInstanceOf(HeartbeatResult.Ok::class.java)
            }

            appA.cache.prewarm(live.contentId) { live }
            appB.cache.getOrLoad(live.contentId) { error("공유 캐시에 있어야 한다") }
            appA.cache.invalidate(live.contentId)
            await().atMost(Duration.ofSeconds(10)).ignoreExceptions().untilAsserted {
                assertThat(appB.cache.getOrLoad(live.contentId) { live.copy(title = "fresh") }.title)
                    .isEqualTo("fresh")
            }
        } finally {
            appB.close()
            appA.close()
        }

        await().atMost(Duration.ofSeconds(20)).ignoreExceptions().untilAsserted {
            assertThat(service.release(acquired.session.sessionId))
                .isInstanceOf(ReleaseResult.Released::class.java)
        }
        assertThat(service.listActive(userId)).isEmpty()
    }

    @Test
    @Order(2)
    fun `리샤딩이 끝난 뒤 클라이언트는 새 슬롯 topology로 세션과 캐시를 처리한다`() {
        cluster.waitUntilReplicasAttached(replicasPerMaster = 1)
        val before = cluster.clusterNodes()
        val masters = before.filter { it.master }
        assertThat(masters).hasSize(3)
        val source = masters.first()
        val target = masters.first { it.id != source.id }
        val movedSlot = source.slots.first().first
        val probeUserId = generateSequence(0) { it + 1 }
            .map { "ha-reshard-probe-$it" }
            .first { SlotHash.getSlot(RedisKeys.slots(it)) == movedSlot }
        val probeService = newLuaService(cluster.newTemplate())
        val probeRedis = cluster.newTemplate()
        repeat(500) { index ->
            val key = "csl:user:{u:$probeUserId}:migrant:$index"
            probeRedis.opsForValue().set(key, "1")
        }
        val migratingSession = probeService.acquire(
            acquireCommand(userId = probeUserId, deviceId = "phone", limit = 1, ttl = Duration.ofSeconds(120)),
        ) as AcquireResult.Granted
        val probeAttempts = AtomicInteger()
        val probeErrors = AtomicInteger()
        val wrongHeartbeats = AtomicInteger()
        val stopProbe = AtomicBoolean(false)
        val probe = thread(start = true, isDaemon = true, name = "reshard-heartbeat-probe") {
            while (!stopProbe.get()) {
                probeAttempts.incrementAndGet()
                try {
                    if (probeService.heartbeat(migratingSession.session.sessionId, Duration.ofSeconds(120)) !is HeartbeatResult.Ok) {
                        wrongHeartbeats.incrementAndGet()
                    }
                } catch (_: Exception) {
                    probeErrors.incrementAndGet()
                }
                Thread.sleep(1)
            }
        }

        cluster.reshardOneSlot(source, target)
        stopProbe.set(true)
        probe.join(5_000)
        cluster.waitUntilClusterOk()
        val heartbeatAfterReshard = runCatching {
            probeService.heartbeat(migratingSession.session.sessionId, Duration.ofSeconds(120))
        }.getOrElse { it }
        println("reshard heartbeat probe attempts=${probeAttempts.get()}, transientErrors=${probeErrors.get()}, wrongResults=${wrongHeartbeats.get()}, after=$heartbeatAfterReshard")
        assertThat(probeAttempts.get()).isGreaterThan(0)
        assertThat(probeRedis.hasKey(RedisKeys.session(probeUserId, migratingSession.session.sessionId))).isTrue()
        probeService.flush(probeUserId)

        val after = cluster.clusterNodes()
        val newSource = after.first { it.id == source.id }
        val newTarget = after.first { it.id == target.id }
        assertThat(newSource.owns(movedSlot)).isFalse()
        assertThat(newTarget.owns(movedSlot)).isTrue()

        val service = newLuaService(cluster.newTemplate())
        lateinit var granted: AcquireResult.Granted
        await().atMost(Duration.ofSeconds(20)).ignoreExceptions().untilAsserted {
            val result = service.acquire(
                acquireCommand(userId = "ha-reshard-user", deviceId = "phone", limit = 2, ttl = Duration.ofSeconds(30)),
            )
            assertThat(result).isInstanceOf(AcquireResult.Granted::class.java)
            granted = result as AcquireResult.Granted
        }
        assertThat(service.heartbeat(granted.session.sessionId, Duration.ofSeconds(30)))
            .isInstanceOf(HeartbeatResult.Ok::class.java)
        assertThat(service.release(granted.session.sessionId))
            .isInstanceOf(ReleaseResult.Released::class.java)

        val appA = newClusterCacheApp(cluster, "ha-reshard-cache-a")
        val appB = newClusterCacheApp(cluster, "ha-reshard-cache-b")
        try {
            val meta = testContentMetadata("live-ha-reshard", "fresh")
            appA.cache.prewarm(meta.contentId) { meta }
            assertThat(appB.cache.getOrLoad(meta.contentId) { error("공유 캐시에 있어야 한다") })
                .isEqualTo(meta)
        } finally {
            appB.close()
            appA.close()
        }
    }

    @Test
    @Order(3)
    fun `마스터 비정상 종료 뒤 자동 페일오버에서도 세션 lookup이 복구된다`() {
        cluster.waitUntilReplicasAttached(replicasPerMaster = 1)
        val service = newLuaService(cluster.newTemplate())
        val userId = "ha-crash-user"
        val acquired = service.acquire(
            acquireCommand(userId = userId, deviceId = "phone", limit = 2, ttl = Duration.ofSeconds(60)),
        ) as AcquireResult.Granted
        val before = cluster.clusterNodes()
        val master = cluster.masterOwning(cluster.keySlot(RedisKeys.slots(userId)), before)
        val replica = cluster.replicaOf(master, before)
        val masterNode = cluster.nodeName(master.port)
        val replicaNode = cluster.nodeName(replica.port)
        await().atMost(Duration.ofSeconds(10)).until {
            val replication = cluster.exec(replicaNode, "info", "replication")
            replication.contains("master_link_status:up") &&
                !replication.contains("master_sync_in_progress:1") &&
                replicationOffset(replication, "slave_repl_offset") == replicationOffset(replication, "master_repl_offset")
        }

        val probeAttempts = AtomicInteger()
        val probeErrors = AtomicInteger()
        val wrongHeartbeats = AtomicInteger()
        val stopProbe = AtomicBoolean(false)
        val heartbeatProbe = thread(start = true, isDaemon = true, name = "crash-failover-heartbeat-probe") {
            while (!stopProbe.get()) {
                probeAttempts.incrementAndGet()
                try {
                    if (service.heartbeat(acquired.session.sessionId, Duration.ofSeconds(60)) !is HeartbeatResult.Ok) {
                        wrongHeartbeats.incrementAndGet()
                    }
                } catch (_: Exception) {
                    probeErrors.incrementAndGet()
                }
                Thread.sleep(5)
            }
        }

        cluster.killNode(masterNode)
        await().atMost(Duration.ofSeconds(45)).until {
            runCatching { cluster.role(replicaNode) }.getOrDefault("") == "master"
        }
        stopProbe.set(true)
        heartbeatProbe.join(5_000)
        cluster.waitUntilClusterOk()
        println("crash failover heartbeat probe attempts=${probeAttempts.get()}, transientErrors=${probeErrors.get()}, wrongResults=${wrongHeartbeats.get()}")
        assertThat(probeAttempts.get()).isGreaterThan(0)
        assertThat(wrongHeartbeats.get()).isZero()

        await().atMost(Duration.ofSeconds(20)).ignoreExceptions().untilAsserted {
            assertThat(service.heartbeat(acquired.session.sessionId, Duration.ofSeconds(60)))
                .isInstanceOf(HeartbeatResult.Ok::class.java)
        }
        assertThat(service.release(acquired.session.sessionId))
            .isInstanceOf(ReleaseResult.Released::class.java)

        cluster.startNode(masterNode)
        await().atMost(Duration.ofSeconds(30)).until {
            runCatching { cluster.role(masterNode) }.getOrDefault("") in setOf("slave", "replica")
        }
        cluster.waitUntilReplicasAttached(replicasPerMaster = 1)
    }

    private fun replicationOffset(info: String, name: String): Long? =
        info.lineSequence()
            .firstOrNull { it.startsWith("$name:") }
            ?.substringAfter(':')
            ?.toLongOrNull()

}
