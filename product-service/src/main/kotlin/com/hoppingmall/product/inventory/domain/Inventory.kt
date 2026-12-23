package com.hoppingmall.product.inventory.domain

import com.hoppingmall.common.BaseEntity
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Table
@Entity
@Table(name = "inventories")
class Inventory private constructor(
    @Column(unique = true, nullable = false)
    val productId: Long,

    @Column(nullable = false)
    var stockQuantity: Int
) : BaseEntity() {

    companion object {
        fun create(productId: Long, stockQuantity: Int): Inventory =
            Inventory(productId = productId, stockQuantity = stockQuantity)
    }
}
