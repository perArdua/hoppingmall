package com.hoppingmall.user

import com.hoppingmall.common.startup.RequiredProfileCheck
import com.hoppingmall.common.time.ServiceTimeZone
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication(scanBasePackages = ["com.hoppingmall.user", "com.hoppingmall.common", "com.hoppingmall.dlq"])
class UserServiceApplication

fun main(args: Array<String>) {
    ServiceTimeZone.apply()
    runApplication<UserServiceApplication>(*args) {
        addInitializers(RequiredProfileCheck())
    }
}
