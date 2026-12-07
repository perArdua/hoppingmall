package com.hoppingmall.common.time

import java.time.ZoneId
import java.util.TimeZone

object ServiceTimeZone {
    val ZONE: ZoneId = ZoneId.of("Asia/Seoul")

    fun apply() {
        TimeZone.setDefault(TimeZone.getTimeZone(ZONE))
    }
}
