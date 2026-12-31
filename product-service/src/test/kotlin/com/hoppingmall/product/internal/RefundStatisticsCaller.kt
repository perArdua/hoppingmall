package com.hoppingmall.product.internal

interface RefundStatisticsCaller {
    fun refund(
        productId: Long,
        quantity: Long?,
        amount: String?,
        productPrice: String? = null,
        requestKey: String? = null
    ): CallerAnswer
}
