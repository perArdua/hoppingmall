package com.hoppingmall.consistency.support

import org.springframework.test.context.DynamicPropertyRegistry
import org.testcontainers.containers.MySQLContainer

object MySqlContainerSupport {

    private val container: MySQLContainer<*> by lazy {
        MySQLContainer("mysql:8.0.44")
            .withUsername("root")
            .withPassword("test")
            .withCommand("--innodb-lock-wait-timeout=20")
            .also { it.start() }
    }

    fun jdbcUrl(database: String): String =
        "jdbc:mysql://${container.host}:${container.getMappedPort(MySQLContainer.MYSQL_PORT)}/$database" +
            "?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true"

    val username: String get() = container.username

    val password: String get() = container.password

    fun register(registry: DynamicPropertyRegistry, database: String) {
        registry.add("spring.datasource.url") { jdbcUrl(database) }
        registry.add("spring.datasource.username") { container.username }
        registry.add("spring.datasource.password") { container.password }
    }
}
