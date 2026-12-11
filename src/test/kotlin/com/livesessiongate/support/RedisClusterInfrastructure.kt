package com.livesessiongate.support

import io.lettuce.core.internal.HostAndPort
import io.lettuce.core.resource.ClientResources
import io.lettuce.core.resource.DnsResolvers
import io.lettuce.core.resource.MappingSocketAddressResolver
import io.lettuce.core.cluster.ClusterClientOptions
import io.lettuce.core.cluster.ClusterTopologyRefreshOptions
import org.springframework.data.redis.connection.RedisClusterConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Redis 7.4 마스터 3대. 노드는 Docker 호스트 IP로 서로를 찾고,
 * 테스트 프로세스는 그 주소를 127.0.0.1의 공개 포트로 바꿔 붙는다.
 */
class RedisClusterHandle(
    private val nodes: List<Node>,
    private val announceIp: String,
    private val resources: ClientResources,
) : AutoCloseable {
    data class Node(val name: String, val clientPort: Int)

    data class ClusterNodeInfo(
        val id: String,
        val port: Int,
        val flags: List<String>,
        val masterId: String?,
        val slots: List<IntRange>,
    ) {
        val master: Boolean get() = "master" in flags
        val replica: Boolean get() = "slave" in flags || "replica" in flags

        fun owns(slot: Int): Boolean = slots.any { slot in it }
    }

    fun newFactory(): LettuceConnectionFactory {
        val config = RedisClusterConfiguration(nodes.map { "127.0.0.1:${it.clientPort}" })
        val options = ClusterClientOptions.builder()
            .topologyRefreshOptions(
                ClusterTopologyRefreshOptions.builder()
                    .enablePeriodicRefresh(java.time.Duration.ofSeconds(5))
                    .enableAllAdaptiveRefreshTriggers()
                    .build(),
            )
            .build()
        val client = LettuceClientConfiguration.builder()
            .clientOptions(options)
            .clientResources(resources)
            .commandTimeout(java.time.Duration.ofSeconds(1))
            .build()
        return LettuceConnectionFactory(config, client).apply {
            afterPropertiesSet()
            start()
        }
    }

    fun newTemplate(): StringRedisTemplate {
        val template = StringRedisTemplate(newFactory())
        template.afterPropertiesSet()
        return template
    }

    fun flush() {
        nodes.forEach { node ->
            val output = exec(node.name, "FLUSHALL")
            check(output.contains("OK")) {
                "Redis Cluster FLUSHALL에 실패했습니다. ${node.name} $output"
            }
        }
    }

    fun exec(nodeName: String, vararg args: String, timeoutSeconds: Long = 10): String {
        val process = ProcessBuilder(listOf("docker", "exec", nodeName, "redis-cli") + args.toList())
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        check(finished && process.exitValue() == 0) {
            "Redis 명령에 실패했습니다. $nodeName ${args.joinToString(" ")}\n$output"
        }
        return output.trim()
    }

    fun clusterNodes(): List<ClusterNodeInfo> =
        parseClusterNodes(exec(nodes.first().name, "cluster", "nodes"))

    fun keySlot(key: String): Int =
        exec(nodes.first().name, "cluster", "keyslot", key).trim().toInt()

    fun role(nodeName: String): String =
        exec(nodeName, "role").lineSequence().first().trim()

    fun nodeName(port: Int): String =
        nodes.firstOrNull { it.clientPort == port }?.name
            ?: error("port $port 인 Redis Cluster 노드가 없습니다")

    fun masterOwning(slot: Int, topology: List<ClusterNodeInfo> = clusterNodes()): ClusterNodeInfo =
        topology.firstOrNull { it.master && it.owns(slot) }
            ?: error("slot $slot 을 가진 마스터가 없습니다")

    fun replicaOf(master: ClusterNodeInfo, topology: List<ClusterNodeInfo> = clusterNodes()): ClusterNodeInfo =
        topology.firstOrNull { it.replica && it.masterId == master.id }
            ?: error("${master.id}의 레플리카가 없습니다")

    fun manualFailover(replica: ClusterNodeInfo) {
        val output = exec(nodeName(replica.port), "cluster", "failover", timeoutSeconds = 30)
        check(!output.lineSequence().any { it.startsWith("ERR") }) {
            "Redis manual failover에 실패했습니다. $output"
        }
    }

    fun killNode(nodeName: String) {
        dockerCommand("kill", nodeName)
    }

    fun startNode(nodeName: String) {
        dockerCommand("start", nodeName)
    }

    fun reshardOneSlot(source: ClusterNodeInfo, target: ClusterNodeInfo) {
        exec(
            nodes.first().name,
            "--cluster", "reshard", "$announceIp:${source.port}",
            "--cluster-from", source.id,
            "--cluster-to", target.id,
            "--cluster-slots", "1",
            "--cluster-yes",
            timeoutSeconds = 90,
        )
    }

    fun waitUntilReplicasAttached(replicasPerMaster: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            val topology = clusterNodes()
            val masters = topology.filter { it.master && it.slots.isNotEmpty() }
            val replicas = topology.filter { it.replica }
            if (
                masters.isNotEmpty() &&
                topology.count { it.master } == masters.size &&
                replicas.size == masters.size * replicasPerMaster &&
                masters.all { master -> replicas.any { it.masterId == master.id } }
            ) {
                return
            }
            Thread.sleep(200)
        }
        error("Redis Cluster 레플리카가 붙지 않았습니다. replicasPerMaster=$replicasPerMaster")
    }

    fun waitUntilClusterOk() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        var last = ""
        while (System.nanoTime() < deadline) {
            last = exec(nodes.first().name, "cluster", "info")
            if (last.contains("cluster_state:ok")) return
            Thread.sleep(200)
        }
        error("Redis Cluster 상태가 ok가 아닙니다. $last")
    }

    override fun close() {
        nodes.forEach { node ->
            ProcessBuilder("docker", "rm", "-f", node.name).start().waitFor(20, TimeUnit.SECONDS)
        }
        runCatching { resources.shutdown().get(5, TimeUnit.SECONDS) }
    }

    private fun dockerCommand(vararg args: String) {
        val process = ProcessBuilder(listOf("docker") + args.toList()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == 0) {
            "Docker 명령에 실패했습니다. ${args.joinToString(" ")}\n$output"
        }
    }

    private fun parseClusterNodes(output: String): List<ClusterNodeInfo> =
        output.lineSequence()
            .filter { it.isNotBlank() }
            .map { line ->
                val fields = line.trim().split(Regex("\\s+"))
                val endpoint = fields[1].substringBefore('@')
                val flags = fields[2].split(',')
                val slotRanges = fields.drop(8).mapNotNull { token ->
                    if (token.startsWith("[")) return@mapNotNull null
                    val range = token.split('-', limit = 2)
                    val start = range[0].toIntOrNull() ?: return@mapNotNull null
                    val end = range.getOrNull(1)?.toIntOrNull() ?: start
                    start..end
                }
                ClusterNodeInfo(
                    id = fields[0],
                    port = endpoint.substringAfterLast(':').toInt(),
                    flags = flags,
                    masterId = fields[3].takeIf { it != "-" },
                    slots = slotRanges,
                )
            }
            .toList()
}

object RedisClusterInfrastructure {
    fun start(replicasPerMaster: Int = 0): RedisClusterHandle {
        val announceIp = dockerHostIp()
        val nodeCount = 3 * (1 + replicasPerMaster)
        val nodes = mutableListOf<RedisClusterHandle.Node>()
        try {
            repeat(nodeCount) {
                nodes += startNode(announceIp)
            }
            nodes.forEach { waitUntilOpen(it.clientPort) }
            val addresses = nodes.joinToString(" ") { "$announceIp:${it.clientPort}" }
            val create = ProcessBuilder(
                listOf("docker", "exec", nodes.first().name, "redis-cli", "--cluster", "create") +
                    addresses.split(" ") +
                    listOf("--cluster-replicas", replicasPerMaster.toString(), "--cluster-yes"),
            ).redirectErrorStream(true).start()
            val createOutput = create.inputStream.bufferedReader().readText()
            check(create.waitFor(60, TimeUnit.SECONDS) && create.exitValue() == 0 && createOutput.contains("All 16384 slots covered")) {
                "Redis Cluster 구성을 끝내지 못했습니다. $createOutput"
            }
            val handle = RedisClusterHandle(nodes, announceIp, newResources())
            handle.waitUntilClusterOk()
            if (replicasPerMaster > 0) handle.waitUntilReplicasAttached(replicasPerMaster)
            return handle
        } catch (failure: Throwable) {
            nodes.forEach { node ->
                ProcessBuilder("docker", "rm", "-f", node.name).start().waitFor(20, TimeUnit.SECONDS)
            }
            throw failure
        }
    }

    private fun startNode(announceIp: String): RedisClusterHandle.Node {
        var lastOutput = ""
        repeat(10) {
            val clientPort = freePort()
            val busPort = freePort()
            val name = "lsg-rc-${UUID.randomUUID().toString().take(8)}"
            val started = ProcessBuilder(
                "docker", "run", "-d", "--name", name,
                "-p", "$clientPort:6379", "-p", "$busPort:16379",
                "redis:7.4",
                "redis-server",
                "--port", "6379",
                "--cluster-enabled", "yes",
                "--cluster-config-file", "/data/nodes.conf",
                "--cluster-node-timeout", "15000",
                "--appendonly", "no",
                "--bind", "0.0.0.0",
                "--protected-mode", "no",
                "--cluster-announce-ip", announceIp,
                "--cluster-announce-port", clientPort.toString(),
                "--cluster-announce-bus-port", busPort.toString(),
            ).redirectErrorStream(true).start()
            val output = started.inputStream.bufferedReader().readText()
            if (started.waitFor(60, TimeUnit.SECONDS) && started.exitValue() == 0) {
                return RedisClusterHandle.Node(name, clientPort)
            }
            lastOutput = output
            if (!output.contains("ports are not available")) {
                error("Redis Cluster 노드를 시작하지 못했습니다. $output")
            }
        }
        error("Redis Cluster 노드 포트를 열지 못했습니다. $lastOutput")
    }

    private fun newResources(): ClientResources = ClientResources.builder()
        .socketAddressResolver(
            MappingSocketAddressResolver.create(DnsResolvers.UNRESOLVED) { hostAndPort ->
                HostAndPort.of("127.0.0.1", hostAndPort.port)
            },
        )
        .build()

    private fun dockerHostIp(): String {
        val process = ProcessBuilder("docker", "run", "--rm", "redis:7.4", "getent", "hosts", "host.docker.internal")
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText().trim()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) {
            "Docker 호스트 주소를 찾지 못했습니다. $output"
        }
        return output.substringBefore(" ").also { check(it.isNotBlank()) { output } }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun waitUntilOpen(port: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            val open = try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200); true }
            } catch (_: Exception) {
                false
            }
            if (open) return
            Thread.sleep(100)
        }
        error("Redis Cluster 노드가 열리지 않았습니다. port=$port")
    }
}
