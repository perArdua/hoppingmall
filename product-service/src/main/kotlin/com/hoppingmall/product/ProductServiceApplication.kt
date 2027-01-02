package com.hoppingmall.product

import com.hoppingmall.common.startup.RequiredProfileCheck
import com.hoppingmall.common.time.ServiceTimeZone
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication(scanBasePackages = ["com.hoppingmall.product", "com.hoppingmall.common", "com.hoppingmall.idempotency", "com.hoppingmall.cache", "com.hoppingmall.dlq"])
class ProductServiceApplication

fun main(args: Array<String>) {
    ServiceTimeZone.apply()
    runApplication<ProductServiceApplication>(*args) {
        addInitializers(RequiredProfileCheck())
    }
}
