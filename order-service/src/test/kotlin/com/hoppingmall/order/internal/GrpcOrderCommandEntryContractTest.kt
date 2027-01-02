package com.hoppingmall.order.internal

import com.hoppingmall.order.grpc.OrderCommandServer
import com.hoppingmall.order.order.enum.OrderStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock

@DisplayName("gRPC로 받는 주문 닫기가 지키는 약속")
class GrpcOrderCommandEntryContractTest : OrderCommandEntryContract() {

    private val server = OrderCommandServer(InternalOrderCloseService(orderRepository, refundRepository, mock()))

    override val caller = GrpcOrderCommandCaller(server)

    @AfterEach
    fun stopServer() = server.close()

    @Test
    fun 처음_닫기와_이미_닫힌_주문을_already로_구별해_답한다() {
        given(OrderStatus.PAID, refund(full = true, completed = true))

        val answers = List(2) { server.close(ORDER_ID) }

        assertThat(answers.map { it.closed.already }).containsExactly(false, true)
    }

    @Test
    fun 닫을_수_없으면_그때의_주문_상태를_알린다() {
        given(OrderStatus.CANCEL_FAILED, refund(full = true, completed = true))

        assertThat(server.close(ORDER_ID).notClosable.status).isEqualTo("CANCEL_FAILED")
    }
}
