package com.hoppingmall.payment

import com.hoppingmall.common.startup.RequiredProfileCheck
import com.hoppingmall.common.time.ServiceTimeZone
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication(scanBasePackages = ["com.hoppingmall.payment", "com.hoppingmall.common", "com.hoppingmall.idempotency", "com.hoppingmall.dlq", "com.hoppingmall.outbox"])
@EnableScheduling
class PaymentServiceApplication

fun main(args: Array<String>) {
    ServiceTimeZone.apply()
    runApplication<PaymentServiceApplication>(*args) {
        addInitializers(RequiredProfileCheck())
    }
}
