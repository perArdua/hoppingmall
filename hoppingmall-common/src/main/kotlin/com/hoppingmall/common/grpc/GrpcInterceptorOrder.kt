package com.hoppingmall.common.grpc

import net.devh.boot.grpc.common.util.InterceptorOrder

object GrpcInterceptorOrder {
    const val INTERNAL_TOKEN = InterceptorOrder.ORDER_SECURITY_AUTHENTICATION
    const val TELEMETRY = INTERNAL_TOKEN + 1000
    const val REQUEST_CONTEXT = TELEMETRY + 1000
    const val EXCEPTION_MAPPING = REQUEST_CONTEXT + 1000
    const val HANDLER_POOL = EXCEPTION_MAPPING + 1000
}
