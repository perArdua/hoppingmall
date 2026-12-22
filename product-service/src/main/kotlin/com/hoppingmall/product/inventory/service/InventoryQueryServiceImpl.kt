package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.dto.response.InventoryResponse
import com.hoppingmall.product.inventory.exception.InventoryNotFoundException
import com.hoppingmall.product.product.service.ProductStockReader
import org.springframework.cache.annotation.Cacheable
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
@Transactional(readOnly = true)
class InventoryQueryServiceImpl(
    private val inventoryRepository: InventoryRepository,
    private val productStockReader: ProductStockReader
) : InventoryQueryService {

    @Cacheable(cacheNames = ["inventory"], key = "#productId", sync = true)
    override fun getStock(productId: Long): InventoryResponse {
        val inventory = inventoryRepository.findByProductId(productId)
            ?.takeIf { it.deletedAt == null }
            ?: throw InventoryNotFoundException()

        return InventoryResponse.from(inventory).copy(stockQuantity = productStockReader.stockOf(inventory))
    }
}
