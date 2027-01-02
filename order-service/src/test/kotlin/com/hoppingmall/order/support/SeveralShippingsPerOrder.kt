package com.hoppingmall.order.support

import org.springframework.jdbc.core.JdbcTemplate

object SeveralShippingsPerOrder {

    fun allow(jdbcTemplate: JdbcTemplate, block: () -> Unit) {
        jdbcTemplate.execute("ALTER TABLE shippings DROP INDEX $UNIQUE_KEY")
        try {
            block()
        } finally {
            jdbcTemplate.update("DELETE later FROM shippings later JOIN shippings earlier ON earlier.order_id = later.order_id AND earlier.id < later.id")
            jdbcTemplate.execute("ALTER TABLE shippings ADD UNIQUE KEY $UNIQUE_KEY (order_id)")
        }
    }

    private const val UNIQUE_KEY = "uk_shippings_order_id"
}
