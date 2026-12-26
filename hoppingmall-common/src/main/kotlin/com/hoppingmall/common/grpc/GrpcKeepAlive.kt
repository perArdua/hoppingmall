package com.hoppingmall.common.grpc

import java.time.Duration

object GrpcKeepAlive {
    val CLIENT_PING_INTERVAL: Duration = Duration.ofSeconds(10)
    val CLIENT_PING_TIMEOUT: Duration = Duration.ofSeconds(5)
    val SERVER_MIN_PING_INTERVAL: Duration = Duration.ofSeconds(5)
}
