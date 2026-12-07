package com.hoppingmall.order.port

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import io.github.resilience4j.retry.annotation.Retry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.web.client.RestTemplateBuilder
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestTemplate
import java.time.Duration

@Component
@Profile("!grpc")
class HttpPaymentQueryAdapter(
    @Value("\${services.payment-service.url:http://localhost:8085}") private val paymentServiceUrl: String,
    restTemplateBuilder: RestTemplateBuilder
) : PaymentQueryPort {

    private val logger = LoggerFactory.getLogger(HttpPaymentQueryAdapter::class.java)

    private val restTemplate: RestTemplate = restTemplateBuilder
        .connectTimeout(Duration.ofSeconds(2))
        .readTimeout(Duration.ofSeconds(5))
        .build()

    @CircuitBreaker(name = "payment-query")
    @Retry(name = "payment-query", fallbackMethod = "findByOrderIdFallback")
    override fun findByOrderId(orderId: Long): PaymentInfo? =
        try {
            restTemplate.getForObject(
                "$paymentServiceUrl/internal/api/v1/payments/by-order/$orderId",
                PaymentInfo::class.java
            )
        } catch (e: HttpClientErrorException.NotFound) {
            null
        }

    @CircuitBreaker(name = "payment-query", fallbackMethod = "findByOrderIdOrThrowIfUnavailableFallback")
    @Retry(name = "payment-query")
    override fun findByOrderIdOrThrowIfUnavailable(orderId: Long): PaymentInfo? =
        try {
            restTemplate.getForObject(
                "$paymentServiceUrl/internal/api/v1/payments/by-order/$orderId",
                PaymentInfo::class.java
            )
        } catch (e: HttpClientErrorException.NotFound) {
            null
        }

    @CircuitBreaker(name = "payment-query")
    @Retry(name = "payment-query", fallbackMethod = "findByIdFallback")
    override fun findById(paymentId: Long): PaymentInfo? =
        try {
            restTemplate.getForObject(
                "$paymentServiceUrl/internal/api/v1/payments/$paymentId",
                PaymentInfo::class.java
            )
        } catch (e: HttpClientErrorException.NotFound) {
            null
        }

    private fun findByOrderIdFallback(orderId: Long, e: Exception): PaymentInfo? {
        logger.warn("CB fallback: 주문별 결제 조회 실패 orderId=$orderId", e)
        throw PaymentQueryUnavailableException("주문별 결제 조회 실패 orderId=$orderId", e)
    }

    private fun findByOrderIdOrThrowIfUnavailableFallback(orderId: Long, e: Exception): PaymentInfo? {
        logger.warn("CB fallback: 주문별 결제 조회 불가 orderId=$orderId", e)
        throw PaymentQueryUnavailableException("주문별 결제 조회 실패 orderId=$orderId", e)
    }

    private fun findByIdFallback(paymentId: Long, e: Exception): PaymentInfo? {
        logger.warn("CB fallback: 결제 조회 실패 paymentId=$paymentId", e)
        throw PaymentQueryUnavailableException("결제 조회 실패 paymentId=$paymentId", e)
    }
}
