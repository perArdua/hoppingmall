package com.hoppingmall.common.grpc

import com.hoppingmall.common.config.MdcFilter
import io.grpc.Metadata

object GrpcRequestContextKeys {
    val TRACE_ID: Metadata.Key<String> = keyOf(MdcFilter.TRACE_ID_HEADER)
    val GLOBAL_TRACE_ID: Metadata.Key<String> = keyOf(MdcFilter.GLOBAL_TRACE_ID_HEADER)
    val USER_ID: Metadata.Key<String> = keyOf(MdcFilter.USER_ID_HEADER)

    private fun keyOf(header: String): Metadata.Key<String> = Metadata.Key.of(header, Metadata.ASCII_STRING_MARSHALLER)
}
