package com.hoppingmall.payment.payment.service

import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection

@Component
class PaymentStatusReader(
    private val jdbcTemplate: JdbcTemplate,
    transactionManager: PlatformTransactionManager
) {

    private val transactionTemplate = TransactionTemplate(transactionManager).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    fun findAfterRunningChange(orderId: Long): String? = transactionTemplate.execute {
        jdbcTemplate.query(SELECT_ID, { rs, _ -> rs.getLong(1) }, orderId).firstOrNull()?.let { paymentId ->
            jdbcTemplate.execute(ConnectionCallback { connection -> lockAndRead(connection, paymentId) })
        }
    }

    private fun lockAndRead(connection: Connection, paymentId: Long): String? {
        val restoreTo = sessionLockWait(connection)
        setSessionLockWait(connection, LOCK_WAIT_SECONDS)
        try {
            return connection.prepareStatement(SELECT_STATUS_LOCKED).use { statement ->
                statement.setLong(1, paymentId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        } finally {
            setSessionLockWait(connection, restoreTo)
        }
    }

    private fun sessionLockWait(connection: Connection): Long =
        connection.createStatement().use { statement ->
            statement.executeQuery(SELECT_LOCK_WAIT).use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    private fun setSessionLockWait(connection: Connection, seconds: Long) {
        connection.createStatement().use { it.execute("$SET_LOCK_WAIT$seconds") }
    }

    companion object {
        const val LOCK_WAIT_SECONDS = 3L
        private const val SELECT_ID = "SELECT id FROM payments WHERE order_id = ? ORDER BY active_order_id IS NULL, id DESC LIMIT 1"
        private const val SELECT_STATUS_LOCKED = "SELECT status FROM payments WHERE id = ? FOR SHARE"
        private const val SELECT_LOCK_WAIT = "SELECT @@SESSION.innodb_lock_wait_timeout"
        private const val SET_LOCK_WAIT = "SET SESSION innodb_lock_wait_timeout = "
    }
}
