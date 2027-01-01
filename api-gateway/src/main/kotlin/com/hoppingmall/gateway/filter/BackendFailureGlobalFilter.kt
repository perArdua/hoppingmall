package com.hoppingmall.gateway.filter

import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.core.Ordered
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

@Component
class BackendFailureGlobalFilter : GlobalFilter, Ordered {

    override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> =
        chain.filter(exchange).doOnError { e -> exchange.attributes[ROUTING_ERROR_ATTR] = e }

    override fun getOrder(): Int = ORDER

    companion object {
        const val ORDER = IdentityProofGlobalFilter.ORDER + 1
        const val ROUTING_ERROR_ATTR = "gateway.routing-error"
    }
}
