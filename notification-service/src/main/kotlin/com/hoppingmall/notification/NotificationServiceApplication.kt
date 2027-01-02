package com.hoppingmall.notification

import com.hoppingmall.common.startup.RequiredProfileCheck
import com.hoppingmall.common.time.ServiceTimeZone
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication(scanBasePackages = ["com.hoppingmall.notification", "com.hoppingmall.common", "com.hoppingmall.dlq"])
class NotificationServiceApplication

fun main(args: Array<String>) {
    ServiceTimeZone.apply()
    runApplication<NotificationServiceApplication>(*args) {
        addInitializers(RequiredProfileCheck())
    }
}
