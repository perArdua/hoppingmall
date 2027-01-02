package com.hoppingmall.product.internal

import com.hoppingmall.product.product.domain.repository.ProductImageRepository
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/internal/api/v1/products")
class InternalProductController(
    private val productImageRepository: ProductImageRepository
) {

    @GetMapping("/{id}/image-url")
    fun getProductImageUrl(@PathVariable id: Long): ResponseEntity<String> {
        val images = productImageRepository.findByProductIdOrderBySortOrder(id)
        return ResponseEntity.ok(images.firstOrNull()?.imageUrl ?: "")
    }
}
