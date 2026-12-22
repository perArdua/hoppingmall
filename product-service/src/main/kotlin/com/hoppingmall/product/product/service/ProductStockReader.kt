package com.hoppingmall.product.product.service

import com.hoppingmall.product.inventory.domain.Inventory
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.service.BucketStockService
import com.hoppingmall.product.product.dto.response.ProductResponse
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

@Component
class ProductStockReader(
    private val inventoryRepository: InventoryRepository,
    private val bucketStockService: BucketStockService
) {

    fun stocks(productIds: Collection<Long>): Map<Long, Int> {
        if (productIds.isEmpty()) return emptyMap()
        return stocksOf(inventoryRepository.findAllByProductIdIn(productIds.distinct()).filter { it.deletedAt == null })
    }

    fun stocksOf(inventories: Collection<Inventory>): Map<Long, Int> {
        if (!bucketStockService.enabled) return inventories.associate { it.productId to it.stockQuantity }
        val totals = bucketStockService.totalStocks(inventories.map { it.productId })
        return inventories.associate { it.productId to (totals[it.productId] ?: it.stockQuantity) }
    }

    fun stock(productId: Long): Int = stocks(listOf(productId))[productId] ?: 0

    fun stockOf(inventory: Inventory): Int = stocksOf(listOf(inventory)).getValue(inventory.productId)

    @Transactional(readOnly = true)
    fun withInStock(response: ProductResponse): ProductResponse =
        response.copy(inStock = stock(response.id) > 0)
}
