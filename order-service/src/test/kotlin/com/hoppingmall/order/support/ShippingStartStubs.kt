package com.hoppingmall.order.support

import com.hoppingmall.order.port.PaymentQueryPort
import org.mockito.kotlin.mock
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus

fun paidPaymentQueryPort(): PaymentQueryPort = mock(defaultAnswer = { "SUCCESS" })

fun stubTransactionManager(): PlatformTransactionManager = object : PlatformTransactionManager {
    override fun getTransaction(definition: TransactionDefinition?): TransactionStatus = SimpleTransactionStatus()
    override fun commit(status: TransactionStatus) = Unit
    override fun rollback(status: TransactionStatus) = Unit
}
