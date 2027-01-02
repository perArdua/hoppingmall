package com.hoppingmall.payment.grpc

import com.hoppingmall.common.BusinessException
import com.hoppingmall.payment.grpc.CancelPaymentByOrderResponseKt.cancelled
import com.hoppingmall.payment.grpc.CancelPaymentByOrderResponseKt.noPayment
import com.hoppingmall.payment.grpc.CancelPaymentByOrderResponseKt.notCancellable
import com.hoppingmall.payment.grpc.CancelPaymentByOrderResponseKt.pending
import com.hoppingmall.payment.payment.exception.PaymentCancelInProgressException
import com.hoppingmall.payment.payment.exception.PaymentInvalidStateException
import com.hoppingmall.payment.payment.exception.PaymentNotFoundException
import com.hoppingmall.payment.payment.service.PaymentCommandService
import net.devh.boot.grpc.server.service.GrpcService
import org.slf4j.LoggerFactory

@GrpcService
class GrpcPaymentCommandService(
    private val paymentCommandService: PaymentCommandService,
    private val rejections: PaymentCommandRejections
) : PaymentCommandServiceGrpcKt.PaymentCommandServiceCoroutineImplBase() {

    private val log = LoggerFactory.getLogger(javaClass)

    override suspend fun cancelPaymentByOrder(request: CancelPaymentByOrderRequest): CancelPaymentByOrderResponse {
        require(request.orderId > 0) { "order_id must be positive" }
        val paymentId = paymentCommandService.findPaymentIdByOrderId(request.orderId)
        if (paymentId == null) {
            rejections.record(PaymentCommandRejection.CANCEL_NO_PAYMENT)
            return cancelPaymentByOrderResponse { noPayment = noPayment {} }
        }
        return try {
            val cancellation = paymentCommandService.cancelOrConfirmCancelled(paymentId)
            cancelPaymentByOrderResponse { cancelled = cancelled { already = cancellation.alreadyCancelled } }
        } catch (e: PaymentNotFoundException) {
            rejected(PaymentCommandRejection.CANCEL_NO_PAYMENT, e)
            cancelPaymentByOrderResponse { noPayment = noPayment {} }
        } catch (e: PaymentCancelInProgressException) {
            rejected(PaymentCommandRejection.CANCEL_PENDING, e)
            cancelPaymentByOrderResponse { pending = pending {} }
        } catch (e: PaymentInvalidStateException) {
            rejected(PaymentCommandRejection.CANCEL_NOT_CANCELLABLE, e)
            cancelPaymentByOrderResponse { notCancellable = notCancellable { status = e.status?.name.orEmpty() } }
        }
    }

    private fun rejected(rejection: PaymentCommandRejection, e: BusinessException) {
        rejections.record(rejection)
        log.warn("BusinessException: code={}, message={}", e.errorCode.code, e.errorCode.message)
    }
}
