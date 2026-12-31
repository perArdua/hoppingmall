package com.hoppingmall.order.port

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import io.github.resilience4j.retry.annotation.Retry
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.web.client.RestTemplateBuilder
import org.springframework.stereotype.Component
import org.springframework.web.client.RestTemplate
import java.time.Duration

@Component
class HttpInventoryCommandAdapter(
    @Value("\${services.product-service.url:http://localhost:8083}") private val productServiceUrl: String,
    restTemplateBuilder: RestTemplateBuilder
) {

    private val restTemplate: RestTemplate = restTemplateBuilder
        .connectTimeout(Duration.ofSeconds(2))
        .readTimeout(Duration.ofSeconds(6))
        .build()

    @CircuitBreaker(name = "inventory-command")
    fun decreaseStock(productId: Long, quantity: Int) {
        restTemplate.postForEntity(
            "$productServiceUrl/internal/api/v1/inventory/$productId/decrease?quantity=$quantity",
            null,
            Void::class.java
        )
    }

    @CircuitBreaker(name = "inventory-command")
    fun increaseStock(productId: Long, quantity: Int, requestKey: String) {
        val headers = org.springframework.http.HttpHeaders()
        headers.set(INCREASE_REQUEST_KEY_HEADER, requestKey)
        restTemplate.postForEntity(
            "$productServiceUrl/internal/api/v1/inventory/$productId/increase?quantity=$quantity",
            org.springframework.http.HttpEntity<Void>(headers),
            Void::class.java
        )
    }

    @CircuitBreaker(name = "inventory-command")
    fun reserveStock(productId: Long, quantity: Int): String {
        val response = restTemplate.postForEntity(
            "$productServiceUrl/internal/api/v1/inventory/$productId/reserve?quantity=$quantity",
            null,
            ReservationResponse::class.java
        )
        return response.body?.reservationId
            ?: throw RuntimeException("재고 예약 응답 없음: productId=$productId")
    }

    @CircuitBreaker(name = "inventory-command")
    @Retry(name = "inventory-confirm")
    fun confirmReservations(reservationIds: List<String>): Boolean {
        val response = restTemplate.postForEntity(
            "$productServiceUrl/internal/api/v1/inventory/reservations/batch-confirm",
            reservationIds,
            ConfirmationResponse::class.java
        )
        return response.body?.confirmed
            ?: throw RuntimeException("재고 확정 응답 없음: reservationIds=$reservationIds")
    }

    @CircuitBreaker(name = "inventory-command")
    fun cancelReservations(reservationIds: List<String>) {
        restTemplate.postForEntity(
            "$productServiceUrl/internal/api/v1/inventory/reservations/batch-cancel",
            reservationIds,
            Void::class.java
        )
    }

    @CircuitBreaker(name = "inventory-command")
    fun cancelConfirmedReservations(reservationIds: List<String>) {
        restTemplate.postForEntity(
            "$productServiceUrl/internal/api/v1/inventory/reservations/batch-cancel-confirmed",
            reservationIds,
            Void::class.java
        )
    }

    companion object {
        const val INCREASE_REQUEST_KEY_HEADER = "X-Request-Key"
    }

    data class ReservationResponse(val reservationId: String = "")
    data class ConfirmationResponse(val confirmed: Boolean? = null)
}
