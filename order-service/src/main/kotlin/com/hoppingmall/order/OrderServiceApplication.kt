package com.hoppingmall.order

import com.hoppingmall.common.startup.RequiredProfileCheck
import com.hoppingmall.common.time.ServiceTimeZone
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableAsync
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication(scanBasePackages = ["com.hoppingmall.order", "com.hoppingmall.common", "com.hoppingmall.idempotency", "com.hoppingmall.dlq", "com.hoppingmall.outbox"])
@EnableAsync
@EnableScheduling
class OrderServiceApplication

fun main(args: Array<String>) {
    ServiceTimeZone.apply()
    runApplication<OrderServiceApplication>(*args) {
        addInitializers(RequiredProfileCheck())
    }
}
