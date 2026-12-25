package com.hoppingmall.common.support

import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.testcontainers.containers.MySQLContainer

object MySqlContainerSupport {

    private val container: MySQLContainer<*> by lazy {
        MySQLContainer("mysql:8.0.44")
            .withUsername("root")
            .withPassword("test")
            .also { it.start() }
    }

    fun jdbcUrl(database: String): String =
        "jdbc:mysql://${container.host}:${container.getMappedPort(MySQLContainer.MYSQL_PORT)}/$database" +
            "?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true"

    fun dataSource(database: String): DriverManagerDataSource =
        DriverManagerDataSource(jdbcUrl(database), container.username, container.password)

    fun register(registry: DynamicPropertyRegistry, database: String) {
        registry.add("spring.datasource.url") { jdbcUrl(database) }
        registry.add("spring.datasource.username") { container.username }
        registry.add("spring.datasource.password") { container.password }
    }
}
