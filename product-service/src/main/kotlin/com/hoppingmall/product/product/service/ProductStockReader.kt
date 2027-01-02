package com.hoppingmall.product.product.service

import com.hoppingmall.product.inventory.domain.Inventory
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.service.BucketStockService
import com.hoppingmall.product.inventory.service.HeldStockReader
import com.hoppingmall.product.product.dto.response.ProductResponse
import com.hoppingmall.product.product.dto.response.SoldOutResponse
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@Component
class ProductStockReader(
    private val inventoryRepository: InventoryRepository,
    private val bucketStockService: BucketStockService,
    private val heldStockReader: HeldStockReader,
    transactionManager: PlatformTransactionManager
) {

    private val readOnly = TransactionTemplate(transactionManager).apply { isReadOnly = true }

    fun stocks(productIds: Collection<Long>): Map<Long, Int> {
        if (productIds.isEmpty()) return emptyMap()
        return stocksOf(inventoryRepository.findAllByProductIdIn(productIds.distinct()).filter { it.deletedAt == null })
    }

    fun stocksOf(inventories: Collection<Inventory>): Map<Long, Int> {
        val totals = bucketStockService.totalStocks(inventories.map { it.productId })
        return inventories.associate { it.productId to (totals[it.productId] ?: it.stockQuantity) }
    }

    fun stock(productId: Long): Int = stocks(listOf(productId))[productId] ?: 0

    fun stockOf(inventory: Inventory): Int = stocksOf(listOf(inventory)).getValue(inventory.productId)

    fun withInStock(response: ProductResponse): ProductResponse {
        val stock = readOnly.execute { stock(response.id) } ?: 0
        if (stock > 0) return response.copy(inStock = true)
        val short = heldStockReader.shortOf(listOf(response.id to 1)).singleOrNull()
        return response.copy(inStock = false, soldOut = short?.let { SoldOutResponse.from(it) })
    }
}
