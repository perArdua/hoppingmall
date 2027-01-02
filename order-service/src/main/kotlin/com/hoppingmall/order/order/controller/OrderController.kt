package com.hoppingmall.order.order.controller

import com.hoppingmall.common.ApiResponse
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.idempotency.Idempotent
import com.hoppingmall.order.order.dto.request.OrderCreateRequest
import com.hoppingmall.order.order.dto.request.OrderStatusUpdateRequest
import com.hoppingmall.order.order.dto.response.OrderResponse
import com.hoppingmall.order.order.dto.response.SellerOrderResponse
import com.hoppingmall.order.order.dto.response.toCreatedResponse
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderInvalidStatusException
import com.hoppingmall.order.order.service.OrderCommandService
import com.hoppingmall.order.order.service.OrderQueryService
import com.hoppingmall.order.shipping.service.ShippingCommandService
import jakarta.validation.Valid
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Slice
import org.springframework.data.web.PageableDefault
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api/v1/orders")
@Tag(name = "주문")
class OrderController(
    private val orderCommandService: OrderCommandService,
    private val orderQueryService: OrderQueryService,
    private val shippingCommandService: ShippingCommandService
) {

    @Idempotent(ttlHours = 24, claimByCommit = true)
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun createOrder(
        @AuthenticationPrincipal userPrincipal: UserPrincipal,
        @Valid @RequestBody request: OrderCreateRequest
    ): ResponseEntity<ApiResponse<OrderResponse>> =
        orderCommandService.createOrder(userPrincipal.getUserId(), request).toCreatedResponse()

    @GetMapping("/{orderId}")
    fun getOrder(
        @AuthenticationPrincipal userPrincipal: UserPrincipal,
        @PathVariable orderId: Long
    ): ResponseEntity<ApiResponse<OrderResponse>> {
        val order = orderQueryService.getOrder(orderId, userPrincipal.getUserId(), userPrincipal.getRole() == "ADMIN")
        return ResponseEntity.ok(ApiResponse.success(order))
    }

    @GetMapping
    fun getMyOrders(
        @AuthenticationPrincipal userPrincipal: UserPrincipal,
        @PageableDefault(size = 20) pageable: Pageable
    ): ResponseEntity<ApiResponse<Slice<OrderResponse>>> {
        val orders = orderQueryService.getMyOrders(userPrincipal.getUserId(), pageable)
        return ResponseEntity.ok(ApiResponse.success(orders))
    }

    @GetMapping("/seller")
    fun getSellerOrders(
        @AuthenticationPrincipal userPrincipal: UserPrincipal,
        @RequestParam(required = false) status: OrderStatus?,
        @PageableDefault(size = 20) pageable: Pageable
    ): ResponseEntity<ApiResponse<Slice<SellerOrderResponse>>> {
        val orders = orderQueryService.getSellerOrders(userPrincipal.getUserId(), status, pageable)
        return ResponseEntity.ok(ApiResponse.success(orders))
    }

    @GetMapping("/seller/{orderId}")
    fun getSellerOrder(
        @AuthenticationPrincipal userPrincipal: UserPrincipal,
        @PathVariable orderId: Long
    ): ResponseEntity<ApiResponse<SellerOrderResponse>> {
        val order = orderQueryService.getSellerOrder(orderId, userPrincipal.getUserId())
        return ResponseEntity.ok(ApiResponse.success(order))
    }

    @Idempotent(ttlHours = 24)
    @PatchMapping("/{orderId}/cancel")
    fun cancelOrder(
        @AuthenticationPrincipal userPrincipal: UserPrincipal,
        @PathVariable orderId: Long
    ): ResponseEntity<ApiResponse<OrderResponse>> {
        val order = orderCommandService.cancelOrder(userPrincipal.getUserId(), orderId)
        return ResponseEntity.ok(ApiResponse.success(order))
    }

    @Idempotent(ttlHours = 24)
    @PatchMapping("/{orderId}/status")
    @Operation(description = "주문의 배송 가운데 부른 판매자의 것을 발송(SHIPPED)·배송 완료(DELIVERED)로 바꾼다. 주문 상태는 남은 판매자들의 배송으로 정해진다. 판매자가 여럿인 주문에서 관리자는 seller_id를 보낸다. 관리자에게는 주문 전체(OrderResponse)를, 판매자에게는 판매자 주문 상세와 같은 SellerOrderResponse(자기 항목·자기 합계, 구매자 id 없음, 배송지는 자기 배송이 도착하기 전까지만)를 준다.")
    fun updateOrderStatus(
        @AuthenticationPrincipal userPrincipal: UserPrincipal,
        @PathVariable orderId: Long,
        @Valid @RequestBody request: OrderStatusUpdateRequest
    ): ResponseEntity<ApiResponse<Any>> {
        if (request.status !in SHIPPING_STATUSES) {
            throw OrderInvalidStatusException()
        }
        val userId = userPrincipal.getUserId()
        val order: Any = if (userPrincipal.getRole() == ADMIN_ROLE) {
            shippingCommandService.updateStatusByOrder(userId, orderId, request.status, true, request.sellerId)
        } else {
            shippingCommandService.updateStatusByOrderAsSeller(userId, orderId, request.status)
        }
        return ResponseEntity.ok(ApiResponse.success(order))
    }

    companion object {
        private val SHIPPING_STATUSES = setOf(OrderStatus.SHIPPED, OrderStatus.DELIVERED)
        private const val ADMIN_ROLE = "ADMIN"
    }
}
