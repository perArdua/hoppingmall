package com.hoppingmall.payment.grpc

import com.hoppingmall.order.grpc.OrderIdRequest
import com.hoppingmall.order.grpc.OrderItemListResponse
import com.hoppingmall.order.grpc.OrderItemResponse
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.payment.port.OrderItemInfo
import com.hoppingmall.payment.port.exception.OrderItemQueryFailedException
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.junit.jupiter.MockitoExtension
import java.math.BigDecimal

@DisplayName("GrpcOrderQueryAdapter")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class GrpcOrderQueryAdapterTest {

    private val stub: OrderQueryServiceGrpc.OrderQueryServiceBlockingStub = mock()
    private val adapter = GrpcOrderQueryAdapter(stub)

    @Test
    fun 주문_상품_조회_성공_시_리스트를_반환한다() {
        val response = OrderItemListResponse.newBuilder()
            .addItems(
                OrderItemResponse.newBuilder()
                    .setId(1L)
                    .setProductId(10L)
                    .setQuantity(2)
                    .setTotalPrice("20000")
                    .build()
            )
            .build()
        whenever(stub.findOrderItemsByOrderId(any())).thenReturn(response)

        val result = adapter.findOrderItemsByOrderId(1L)

        assertThat(result).hasSize(1)
        assertThat(result[0].productId).isEqualTo(10L)
        assertThat(result[0].quantity).isEqualTo(2)
    }

    @Test
    fun 주문_상품_조회는_주문_id를_보내고_항목마다_값을_모두_옮긴다() {
        whenever(stub.findOrderItemsByOrderId(OrderIdRequest.newBuilder().setOrderId(7L).build()))
            .thenReturn(
                OrderItemListResponse.newBuilder()
                    .addItems(OrderItemResponse.newBuilder().setId(1L).setProductId(10L).setQuantity(2).setTotalPrice("20000.00").build())
                    .addItems(OrderItemResponse.newBuilder().setId(2L).setProductId(11L).setQuantity(1).setTotalPrice("5000.00").build())
                    .build()
            )

        val result = adapter.findOrderItemsByOrderId(7L)

        assertThat(result).containsExactly(
            OrderItemInfo(id = 1L, productId = 10L, quantity = 2, totalPrice = BigDecimal("20000.00")),
            OrderItemInfo(id = 2L, productId = 11L, quantity = 1, totalPrice = BigDecimal("5000.00"))
        )
    }

    @Test
    fun gRPC_호출_실패_시_예외를_전파한다() {
        whenever(stub.findOrderItemsByOrderId(any()))
            .thenThrow(StatusRuntimeException(Status.UNAVAILABLE))

        assertThatThrownBy { adapter.findOrderItemsByOrderId(1L) }
            .isInstanceOf(StatusRuntimeException::class.java)
    }
}
