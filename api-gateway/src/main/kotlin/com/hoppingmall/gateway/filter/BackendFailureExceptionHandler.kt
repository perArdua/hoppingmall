package com.hoppingmall.gateway.filter

import org.slf4j.LoggerFactory
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.core.Ordered
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebExceptionHandler
import reactor.core.publisher.Mono
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException

@Component
class BackendFailureExceptionHandler : WebExceptionHandler, Ordered {

    override fun handle(exchange: ServerWebExchange, ex: Throwable): Mono<Void> {
        val fromRouting = exchange.getAttribute<Throwable>(BackendFailureGlobalFilter.ROUTING_ERROR_ATTR) === ex
        val failure = if (fromRouting) failureOf(ex) else null
        if (failure == null || exchange.response.isCommitted) {
            return Mono.error(ex)
        }
        log.warn(
            "뒷단 호출 실패 [status={}, route={}, method={}, path={}]: {}",
            failure.status.value(),
            exchange.getAttribute<Route>(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR)?.id,
            exchange.request.method,
            exchange.request.uri.rawPath,
            ex.toString()
        )
        return failure.write(exchange)
    }

    override fun getOrder(): Int = ORDER

    private fun failureOf(e: Throwable): GatewayErrorResponse? = when {
        e is ConnectException || e is UnknownHostException || e is NoRouteToHostException -> GatewayErrorResponse.BACKEND_UNREACHABLE
        e is ResponseStatusException && e.statusCode == HttpStatus.GATEWAY_TIMEOUT -> GatewayErrorResponse.BACKEND_TIMEOUT
        else -> null
    }

    companion object {
        const val ORDER = -2
        private val log = LoggerFactory.getLogger(BackendFailureExceptionHandler::class.java)
    }
}
