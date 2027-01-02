package com.hoppingmall.common.grpc

import io.grpc.Metadata

object GrpcErrorTrailers {
    val ERROR_CODE: Metadata.Key<String> = Metadata.Key.of("x-error-code", Metadata.ASCII_STRING_MARSHALLER)
}
