package com.hoppingmall.common.grpc

import java.time.Duration

object GrpcKeepAlive {
    val CLIENT_PING_INTERVAL: Duration = Duration.ofSeconds(10)
    val SERVER_MIN_PING_INTERVAL: Duration = Duration.ofSeconds(5)
}
