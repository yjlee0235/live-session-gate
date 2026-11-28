package com.livesessiongate

import com.livesessiongate.config.AppProperties
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication

@SpringBootApplication
@EnableConfigurationProperties(AppProperties::class)
class LiveSessionGateApplication

fun main(args: Array<String>) {
    runApplication<LiveSessionGateApplication>(*args)
}
