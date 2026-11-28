package com.livesessiongate.support

import org.testcontainers.containers.MySQLContainer
import org.testcontainers.utility.DockerImageName

object MysqlInfrastructure {
    val container: MySQLContainer<*> by lazy {
        MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withDatabaseName("live_session_gate")
            .withUsername("app")
            .withPassword("app")
            .withReuse(false)
            .also {
                it.start()
                Runtime.getRuntime().addShutdownHook(Thread { runCatching { it.stop() } })
            }
    }
}
