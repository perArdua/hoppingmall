package com.hoppingmall.product.product.controller

import com.hoppingmall.common.ApiResponse
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.idempotency.Idempotent
import com.hoppingmall.product.product.dto.request.ProductCreateRequest
import com.hoppingmall.product.product.exception.ProductNotFoundException
import com.hoppingmall.product.product.dto.request.ProductSearchCondition
import com.hoppingmall.product.product.dto.request.ProductUpdateRequest
import com.hoppingmall.product.product.dto.response.ProductImageResponse
import com.hoppingmall.product.product.dto.response.ProductResponse
import com.hoppingmall.product.product.service.ProductCommandService
import com.hoppingmall.product.product.service.ProductImageService
import com.hoppingmall.product.product.service.ProductOwnershipPolicy
import com.hoppingmall.product.product.service.ProductQueryService
import com.hoppingmall.product.product.service.ProductStockReader
import jakarta.validation.Valid
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Slice
import org.springframework.data.web.SortDefault
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile

@RestController
@RequestMapping("/api/v1/products")
@Tag(name = "상품")
class ProductController(
    private val productQueryService: ProductQueryService,
    private val productCommandService: ProductCommandService,
    private val productImageService: ProductImageService,
    private val productOwnershipPolicy: ProductOwnershipPolicy,
    private val productStockReader: ProductStockReader
) {

    @GetMapping
    fun getProducts(@SortDefault("id") pageable: Pageable): ApiResponse<Slice<ProductResponse>> {
        val products = productQueryService.getProducts(pageable)
        return ApiResponse.success(products)
    }

    @GetMapping("/{productId}")
    fun getProduct(@PathVariable productId: Long): ApiResponse<ProductResponse> {
        val productResponse = productQueryService.getProductById(productId)
            ?: throw ProductNotFoundException()
        return ApiResponse.success(productStockReader.withInStock(productResponse))
    }

    @GetMapping("/seller/{sellerId}")
    fun getProductsBySeller(
        @PathVariable sellerId: Long,
        @SortDefault("id") pageable: Pageable,
        @AuthenticationPrincipal userPrincipal: UserPrincipal?
    ): ApiResponse<Slice<ProductResponse>> {
        val products = if (userPrincipal.canSeeStockOf(sellerId)) {
            productQueryService.getProductsBySellerIdWithStock(sellerId, pageable)
        } else {
            productQueryService.getProductsBySellerId(sellerId, pageable)
        }
        return ApiResponse.success(products)
    }

    @GetMapping("/category/{categoryId}")
    fun getProductsByCategory(
        @PathVariable categoryId: Long,
        @SortDefault("id") pageable: Pageable
    ): ApiResponse<Slice<ProductResponse>> {
        val products = productQueryService.getProductsByCategoryId(categoryId, pageable)
        return ApiResponse.success(products)
    }

    @GetMapping("/search")
    fun searchProducts(
        @ModelAttribute condition: ProductSearchCondition,
        pageable: Pageable
    ): ApiResponse<Slice<ProductResponse>> {
        val products = productQueryService.searchProducts(condition, pageable)
        return ApiResponse.success(products)
    }

    @Idempotent(ttlHours = 24)
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun createProduct(
        @Valid @RequestBody request: ProductCreateRequest,
        @AuthenticationPrincipal userPrincipal: UserPrincipal
    ): ResponseEntity<ApiResponse<ProductResponse>> {
        val sellerId = productOwnershipPolicy.sellerIdForCreate(userPrincipal, request.sellerId)
        val productResponse = productCommandService.createProduct(request.copy(sellerId = sellerId))
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(productResponse))
    }

    @PutMapping("/{productId}")
    fun updateProduct(
        @PathVariable productId: Long,
        @Valid @RequestBody request: ProductUpdateRequest,
        @AuthenticationPrincipal userPrincipal: UserPrincipal
    ): ApiResponse<ProductResponse> {
        productOwnershipPolicy.checkOwner(productId, userPrincipal)
        val productResponse = productCommandService.updateProduct(productId, request)
        return ApiResponse.success(productResponse)
    }

    @DeleteMapping("/{productId}")
    fun deleteProduct(
        @PathVariable productId: Long,
        @AuthenticationPrincipal userPrincipal: UserPrincipal
    ): ApiResponse<Unit> {
        productOwnershipPolicy.checkOwner(productId, userPrincipal)
        productCommandService.deleteProduct(productId)
        return ApiResponse.success(Unit)
    }

    @PostMapping("/images/upload")
    fun uploadProductImage(
        @RequestParam("image") imageFile: MultipartFile,
        @AuthenticationPrincipal userPrincipal: UserPrincipal
    ): ApiResponse<ProductImageResponse> {
        val productImageResponse = productImageService.uploadProductImage(
            imageFile,
            userPrincipal.getUserId(),
            userPrincipal.getRole()
        )
        return ApiResponse.success(productImageResponse)
    }

    private fun UserPrincipal?.canSeeStockOf(sellerId: Long): Boolean =
        this != null && (getRole() == ADMIN_ROLE || getUserId() == sellerId)

    companion object {
        private const val ADMIN_ROLE = "ADMIN"
    }
}
