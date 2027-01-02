package com.hoppingmall.product.product.dto.response

import com.hoppingmall.product.inventory.service.HeldStockReader
import java.time.LocalDateTime

data class SoldOutResponse(
    val mayReturn: Boolean,
    val heldQuantity: Long,
    val heldUntil: LocalDateTime?
) {
    companion object {
        fun from(short: HeldStockReader.ShortStock) = SoldOutResponse(short.mayReturn, short.heldQuantity, short.heldUntil)
    }
}
