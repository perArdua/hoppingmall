package com.hoppingmall.user.support

import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

abstract class MySqlApplicationTestSupport {

    companion object {
        private const val DATABASE = "user_application_test"

        @JvmStatic
        @DynamicPropertySource
        fun mysqlProperties(registry: DynamicPropertyRegistry) {
            MySqlContainerSupport.register(registry, DATABASE)
            registry.add("spring.jpa.hibernate.ddl-auto") { "create-drop" }
        }
    }
}
