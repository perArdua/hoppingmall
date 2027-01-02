package com.hoppingmall.order.grpc

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.grpc.CloseOrderResponseKt.closed
import com.hoppingmall.order.grpc.CloseOrderResponseKt.noOrder
import com.hoppingmall.order.grpc.CloseOrderResponseKt.notClosable
import com.hoppingmall.order.grpc.CloseOrderResponseKt.refundIncomplete
import com.hoppingmall.order.internal.InternalOrderCloseService
import com.hoppingmall.order.internal.InternalOrderCloseService.OrderClosing
import com.hoppingmall.order.order.exception.OrderInvalidStatusException
import com.hoppingmall.order.refund.exception.RefundNotCompletedException
import net.devh.boot.grpc.server.service.GrpcService
import org.slf4j.LoggerFactory

@GrpcService
class GrpcOrderCommandService(
    private val internalOrderCloseService: InternalOrderCloseService,
    private val rejections: OrderCommandRejections
) : OrderCommandServiceGrpcKt.OrderCommandServiceCoroutineImplBase() {

    private val log = LoggerFactory.getLogger(javaClass)

    override suspend fun closeOrder(request: CloseOrderRequest): CloseOrderResponse {
        require(request.orderId > 0) { "order_id must be positive" }
        return try {
            when (internalOrderCloseService.close(request.orderId)) {
                OrderClosing.CLOSED -> closeOrderResponse { closed = closed { already = false } }
                OrderClosing.ALREADY_CLOSED -> closeOrderResponse { closed = closed { already = true } }
                OrderClosing.NO_ORDER -> {
                    rejections.record(OrderCommandRejection.CLOSE_NO_ORDER)
                    closeOrderResponse { noOrder = noOrder {} }
                }
            }
        } catch (e: RefundNotCompletedException) {
            rejected(OrderCommandRejection.CLOSE_REFUND_INCOMPLETE, e)
            closeOrderResponse { refundIncomplete = refundIncomplete {} }
        } catch (e: OrderInvalidStatusException) {
            rejected(OrderCommandRejection.CLOSE_NOT_CLOSABLE, e)
            closeOrderResponse { notClosable = notClosable { status = e.status?.name.orEmpty() } }
        }
    }

    private fun rejected(rejection: OrderCommandRejection, e: BusinessException) {
        rejections.record(rejection)
        log.warn("BusinessException: code={}, message={}", e.errorCode.code, e.errorCode.message)
    }
}
