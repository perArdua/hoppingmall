package com.hoppingmall.settlement

import com.hoppingmall.common.startup.RequiredProfileCheck
import com.hoppingmall.common.time.ServiceTimeZone
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication(scanBasePackages = ["com.hoppingmall.settlement", "com.hoppingmall.common"])
@EnableScheduling
class SettlementServiceApplication

fun main(args: Array<String>) {
    ServiceTimeZone.apply()
    runApplication<SettlementServiceApplication>(*args) {
        addInitializers(RequiredProfileCheck())
    }
}
