package com.hoppingmall.product.product.port

interface SellerQueryPort {
    fun isApprovedSeller(userId: Long): Boolean
}
