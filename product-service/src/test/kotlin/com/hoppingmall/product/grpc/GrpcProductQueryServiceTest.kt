package com.hoppingmall.product.grpc

import com.hoppingmall.product.common.enums.ProductStatus
import com.hoppingmall.product.product.domain.Product
import com.hoppingmall.product.product.domain.ProductImage
import com.hoppingmall.product.product.domain.repository.ProductImageRepository
import com.hoppingmall.product.product.domain.repository.ProductRepository
import com.hoppingmall.product.product.service.ProductStockReader
import com.hoppingmall.product.support.withId
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.InjectMocks
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.whenever
import java.math.BigDecimal

@DisplayName("GrpcProductQueryService")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class GrpcProductQueryServiceTest {

    @Mock
    private lateinit var productRepository: ProductRepository

    @Mock
    private lateinit var productImageRepository: ProductImageRepository

    @Mock
    private lateinit var productStockReader: ProductStockReader

    @InjectMocks
    private lateinit var service: GrpcProductQueryService

    @Test
    fun 상품_단건_조회는_상품의_값과_첫_이미지_주소를_준다() {
        whenever(productRepository.findNullableById(1L)).thenReturn(product(1L, "테스트상품", "10000", ProductStatus.AVAILABLE))
        whenever(productImageRepository.findByProductIdOrderBySortOrder(1L)).thenReturn(
            listOf(
                ProductImage.create(productId = 1L, imageUrl = "http://img.jpg", sortOrder = 0).withId(1L),
                ProductImage.create(productId = 1L, imageUrl = "http://second.jpg", sortOrder = 1).withId(2L)
            )
        )

        val response = runBlocking { service.findProductById(byId(1L)) }

        assertThat(response.id).isEqualTo(1L)
        assertThat(response.name).isEqualTo("테스트상품")
        assertThat(BigDecimal(response.price)).isEqualByComparingTo(BigDecimal("10000"))
        assertThat(response.sellerId).isEqualTo(SELLER_ID)
        assertThat(response.imageUrl).isEqualTo("http://img.jpg")
    }

    @Test
    fun 존재하지_않는_상품의_단건_조회는_NOT_FOUND다() {
        whenever(productRepository.findNullableById(999L)).thenReturn(null)

        assertThatThrownBy { runBlocking { service.findProductById(byId(999L)) } }
            .isInstanceOfSatisfying(StatusException::class.java) {
                assertThat(it.status.code).isEqualTo(Status.Code.NOT_FOUND)
            }
    }

    @Test
    fun 상품_단건_조회는_판매_상태와_재고_수량을_함께_주고_이미지가_없으면_주소를_비워_둔다() {
        whenever(productRepository.findNullableById(1L)).thenReturn(product(1L, "품절상품", "10000", ProductStatus.SOLD_OUT))
        whenever(productImageRepository.findByProductIdOrderBySortOrder(1L)).thenReturn(emptyList())
        whenever(productStockReader.stock(1L)).thenReturn(7)

        val response = runBlocking { service.findProductById(byId(1L)) }

        assertThat(response.status).isEqualTo("SOLD_OUT")
        assertThat(response.stockQuantity).isEqualTo(7)
        assertThat(response.imageUrl).isEmpty()
    }

    @Test
    fun 상품_목록을_ID로_조회한다() {
        whenever(productRepository.findAllById(listOf(1L, 2L))).thenReturn(
            listOf(
                product(1L, "상품1", "10000", ProductStatus.AVAILABLE),
                product(2L, "상품2", "20000", ProductStatus.AVAILABLE)
            )
        )

        val response = runBlocking { service.findProductsByIds(byIds(1L, 2L)) }

        assertThat(response.productsList.map { Triple(it.id, it.name, BigDecimal(it.price).toInt()) })
            .containsExactly(Triple(1L, "상품1", 10000), Triple(2L, "상품2", 20000))
        assertThat(response.productsList.map { it.sellerId }).containsOnly(SELLER_ID)
    }

    @Test
    fun 상품_목록_조회는_상품마다_판매_상태와_재고_수량을_한_번에_묶어_준다() {
        whenever(productRepository.findAllById(listOf(1L, 2L))).thenReturn(
            listOf(
                product(1L, "상품1", "10000", ProductStatus.AVAILABLE),
                product(2L, "상품2", "20000", ProductStatus.SOLD_OUT)
            )
        )
        whenever(productStockReader.stocks(listOf(1L, 2L))).thenReturn(mapOf(1L to 3))

        val response = runBlocking { service.findProductsByIds(byIds(1L, 2L)) }

        assertThat(response.productsList.map { Triple(it.id, it.status, it.stockQuantity) })
            .containsExactly(Triple(1L, "AVAILABLE", 3), Triple(2L, "SOLD_OUT", 0))
    }

    private fun byId(productId: Long) = ProductIdRequest.newBuilder().setProductId(productId).build()

    private fun byIds(vararg productIds: Long) = ProductIdsRequest.newBuilder().addAllProductIds(productIds.toList()).build()

    private fun product(id: Long, name: String, price: String, status: ProductStatus): Product =
        Product.create(
            sellerId = SELLER_ID, categoryId = 1L, name = name,
            description = "설명", price = BigDecimal(price), status = status
        ).withId(id)

    companion object {
        private const val SELLER_ID = 4L
    }
}
