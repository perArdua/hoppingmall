package com.hoppingmall.payment.grpc

import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.service.PaymentStatusReader
import io.grpc.Status
import io.grpc.StatusException
import net.devh.boot.grpc.server.service.GrpcService
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.data.repository.findByIdOrNull

@GrpcService
class GrpcPaymentQueryService(
    private val paymentRepository: PaymentRepository,
    private val paymentStatusReader: PaymentStatusReader
) : PaymentQueryServiceGrpcKt.PaymentQueryServiceCoroutineImplBase() {

    override suspend fun findPaymentByOrderId(request: PaymentOrderIdRequest): PaymentResponse {
        val payment = paymentRepository.findByActiveOrderId(request.orderId)
            ?: paymentRepository.findFirstByOrderIdOrderByIdDesc(request.orderId)
            ?: throw StatusException(Status.NOT_FOUND.withDescription("Payment not found for orderId=${request.orderId}"))
        return paymentResponse {
            id = payment.id!!
            orderId = payment.orderId
            amount = payment.amount.toPlainString()
            pointAmount = payment.pointAmount.toPlainString()
            payment.couponId?.let { couponId = it }
            status = payment.status.name
        }
    }

    override suspend fun findPaymentById(request: PaymentIdRequest): PaymentResponse {
        val payment = paymentRepository.findByIdOrNull(request.paymentId)
            ?: throw StatusException(Status.NOT_FOUND.withDescription("Payment not found for id=${request.paymentId}"))
        return paymentResponse {
            id = payment.id!!
            orderId = payment.orderId
            amount = payment.amount.toPlainString()
            pointAmount = payment.pointAmount.toPlainString()
            payment.couponId?.let { couponId = it }
            status = payment.status.name
        }
    }

    override suspend fun findPaymentStatusAfterRunningChange(request: PaymentOrderIdRequest): PaymentStatusResponse {
        val found = try {
            paymentStatusReader.findAfterRunningChange(request.orderId)
        } catch (e: PessimisticLockingFailureException) {
            throw StatusException(Status.ABORTED.withDescription("Payment is being changed for orderId=${request.orderId}").withCause(e))
        } ?: throw StatusException(Status.NOT_FOUND.withDescription("Payment not found for orderId=${request.orderId}"))
        return paymentStatusResponse { status = found }
    }
}
