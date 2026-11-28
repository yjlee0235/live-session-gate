package com.livesessiongate.support

import org.slf4j.LoggerFactory
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.concurrent.TimeUnit

class RedisHandle(
    val host: String,
    val port: Int,
    private val closer: () -> Unit,
) {
    fun newTemplate(): StringRedisTemplate {
        val factory = LettuceConnectionFactory(RedisStandaloneConfiguration(host, port))
        factory.afterPropertiesSet()
        val template = StringRedisTemplate(factory)
        template.afterPropertiesSet()
        return template
    }

    fun flush(template: StringRedisTemplate) {
        template.connectionFactory?.connection?.use { it.serverCommands().flushDb() }
    }

    fun close() = closer()
}

object RedisInfrastructure {
    private val log = LoggerFactory.getLogger(javaClass)

    val handle: RedisHandle by lazy { start().also { Runtime.getRuntime().addShutdownHook(Thread { it.close() }) } }

    fun start(): RedisHandle {
        if (runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)) {
            log.info("Redis 테스트: Testcontainers 사용")
            val container = GenericContainer(DockerImageName.parse("redis:7.4-alpine"))
                .withExposedPorts(6379)
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1))
                .withStartupTimeout(Duration.ofSeconds(60))
            container.start()
            return RedisHandle(container.host, container.getMappedPort(6379)) {
                runCatching { container.stop() }
            }
        }
        val binary = listOf("redis-server", "/opt/homebrew/bin/redis-server", "/usr/bin/redis-server", "/usr/local/bin/redis-server")
            .firstOrNull { canExec(it) }
        if (binary != null) {
            val port = freePort()
            log.info("Redis 테스트: 로컬 redis-server 포트 {}", port)
            val process = ProcessBuilder(
                binary, "--port", port.toString(), "--bind", "127.0.0.1",
                "--save", "", "--appendonly", "no",
            ).redirectErrorStream(true).start()
            Thread { process.inputStream.copyTo(OutputStream.nullOutputStream()) }.apply { isDaemon = true }.start()
            waitUntilOpen("127.0.0.1", port, Duration.ofSeconds(10))
            return RedisHandle("127.0.0.1", port) {
                process.destroy()
                process.waitFor(3, TimeUnit.SECONDS)
                if (process.isAlive) process.destroyForcibly()
            }
        }
        error(
            "격리된 테스트용 Redis를 시작할 수 없습니다. Docker(Testcontainers) 또는 redis-server 를 설치하세요. " +
                "기존 localhost:6379 데이터는 테스트에서 사용하지 않습니다.",
        )
    }

    private fun canExec(cmd: String): Boolean = try {
        val process = ProcessBuilder(cmd, "--version").start()
        val finished = process.waitFor(5, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        finished && process.exitValue() == 0
    } catch (_: Exception) {
        false
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun isOpen(host: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), 200); true }
    } catch (_: Exception) {
        false
    }

    private fun waitUntilOpen(host: String, port: Int, timeout: Duration) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            if (isOpen(host, port)) return
            Thread.sleep(50)
        }
        error("Redis가 $timeout 안에 $host:$port 에서 기동되지 않았습니다")
    }
}
