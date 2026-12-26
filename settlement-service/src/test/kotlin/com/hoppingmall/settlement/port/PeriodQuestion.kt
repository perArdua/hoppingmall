package com.hoppingmall.settlement.port

import java.time.LocalDateTime

data class PeriodQuestion(val sellerId: Long, val start: LocalDateTime, val end: LocalDateTime)
