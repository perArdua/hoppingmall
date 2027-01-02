package com.hoppingmall.product.product.service

import com.hoppingmall.product.common.enums.ProductStatus
import com.hoppingmall.product.inventory.domain.Inventory
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.service.BucketStockService
import com.hoppingmall.product.inventory.service.HeldStockReader
import com.hoppingmall.product.inventory.service.HeldStockReader.ShortStock
import com.hoppingmall.product.product.dto.response.ProductResponse
import com.hoppingmall.product.product.dto.response.SoldOutResponse
import com.hoppingmall.product.support.withId
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.InjectMocks
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.math.BigDecimal
import java.time.LocalDateTime

@DisplayName("ProductStockReader")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class ProductStockReaderTest {

    @Mock
    private lateinit var inventoryRepository: InventoryRepository

    @Mock
    private lateinit var bucketStockService: BucketStockService

    @Mock
    private lateinit var heldStockReader: HeldStockReader

    @Mock
    private lateinit var transactionManager: PlatformTransactionManager

    @InjectMocks
    private lateinit var reader: ProductStockReader

    @Test
    fun bucket_모드에서는_재고_행의_수량이_아니라_버킷_합을_돌려준다() {
        whenever(inventoryRepository.findAllByProductIdIn(listOf(1L, 2L))).thenReturn(listOf(inventory(1L, 100), inventory(2L, 50)))
        whenever(bucketStockService.totalStocks(listOf(1L, 2L))).thenReturn(mapOf(1L to 93, 2L to 0))

        assertThat(reader.stocks(listOf(1L, 2L))).isEqualTo(mapOf(1L to 93, 2L to 0))
    }

    @Test
    fun bucket_모드에서_버킷이_아직_없는_상품은_재고_행의_수량을_돌려준다() {
        whenever(inventoryRepository.findAllByProductIdIn(listOf(1L, 2L))).thenReturn(listOf(inventory(1L, 100), inventory(2L, 50)))
        whenever(bucketStockService.totalStocks(listOf(1L, 2L))).thenReturn(mapOf(1L to 93))

        assertThat(reader.stocks(listOf(1L, 2L))).isEqualTo(mapOf(1L to 93, 2L to 50))
    }

    @Test
    fun 지워진_재고_행과_재고_행이_없는_상품은_결과에_넣지_않고_버킷도_읽지_않는다() {
        whenever(inventoryRepository.findAllByProductIdIn(listOf(1L, 2L, 3L)))
            .thenReturn(listOf(inventory(1L, 7), inventory(2L, 5).apply { softDelete() }))
        whenever(bucketStockService.totalStocks(listOf(1L))).thenReturn(mapOf(1L to 4))

        assertThat(reader.stocks(listOf(1L, 2L, 3L))).isEqualTo(mapOf(1L to 4))
    }

    @Test
    fun 같은_상품이_여러_번_와도_한_번만_읽는다() {
        whenever(inventoryRepository.findAllByProductIdIn(listOf(1L))).thenReturn(listOf(inventory(1L, 100)))
        whenever(bucketStockService.totalStocks(listOf(1L))).thenReturn(mapOf(1L to 7))

        assertThat(reader.stocks(listOf(1L, 1L))).isEqualTo(mapOf(1L to 7))
    }

    @Test
    fun 상품이_없으면_아무것도_읽지_않는다() {
        assertThat(reader.stocks(emptyList())).isEmpty()
        verifyNoInteractions(inventoryRepository, bucketStockService)
    }

    @Test
    fun 상품_하나의_재고_수량을_돌려주고_재고_정보가_없으면_0을_돌려준다() {
        whenever(inventoryRepository.findAllByProductIdIn(listOf(1L))).thenReturn(listOf(inventory(1L, 100)))
        whenever(inventoryRepository.findAllByProductIdIn(listOf(9L))).thenReturn(emptyList())
        whenever(bucketStockService.totalStocks(listOf(1L))).thenReturn(mapOf(1L to 7))

        assertThat(reader.stock(1L)).isEqualTo(7)
        assertThat(reader.stock(9L)).isZero()
    }

    @Test
    fun 넘겨받은_재고_행은_다시_읽지_않고_지워진_행도_그대로_계산한다() {
        val active = inventory(1L, 100)
        val deleted = inventory(2L, 50).apply { softDelete() }
        whenever(bucketStockService.totalStocks(listOf(1L, 2L))).thenReturn(mapOf(1L to 93, 2L to 41))
        whenever(bucketStockService.totalStocks(listOf(1L))).thenReturn(mapOf(1L to 93))

        assertThat(reader.stocksOf(listOf(active, deleted))).isEqualTo(mapOf(1L to 93, 2L to 41))
        assertThat(reader.stockOf(active)).isEqualTo(93)
        verifyNoInteractions(inventoryRepository)
    }

    @Test
    fun 재고가_있는_상품은_결제를_기다리는_재고를_읽지_않는다() {
        stockIs(3)

        val response = reader.withInStock(response())

        assertThat(response.inStock to response.soldOut).isEqualTo(true to null)
        verifyNoInteractions(heldStockReader)
    }

    @Test
    fun 재고가_없는_상품은_재고를_읽은_트랜잭션을_끝낸_뒤_결제를_기다리는_재고를_읽어_담는다() {
        stockIs(0)
        val heldUntil = LocalDateTime.of(2027, 1, 1, 9, 30)
        whenever(heldStockReader.shortOf(listOf(1L to 1))).thenReturn(listOf(ShortStock(1L, 2, true, heldUntil)))

        val response = reader.withInStock(response())

        assertThat(response.inStock to response.soldOut).isEqualTo(false to SoldOutResponse(true, 2, heldUntil))
        inOrder(transactionManager, heldStockReader) {
            verify(transactionManager).commit(any())
            verify(heldStockReader).shortOf(listOf(1L to 1))
        }
    }

    @Test
    fun 결제를_기다리는_재고를_알_수_없으면_재고가_없다고만_한다() {
        stockIs(0)
        whenever(heldStockReader.shortOf(listOf(1L to 1))).thenReturn(emptyList())

        val response = reader.withInStock(response())

        assertThat(response.inStock to response.soldOut).isEqualTo(false to null)
    }

    private fun stockIs(quantity: Int) {
        whenever(transactionManager.getTransaction(any())).thenReturn(SimpleTransactionStatus())
        whenever(inventoryRepository.findAllByProductIdIn(listOf(1L))).thenReturn(listOf(inventory(1L, 100)))
        whenever(bucketStockService.totalStocks(listOf(1L))).thenReturn(mapOf(1L to quantity))
    }

    private fun response() = ProductResponse(
        id = 1L, sellerId = 2L, categoryId = 3L, name = "상품", description = "설명", price = BigDecimal("1000"),
        status = ProductStatus.AVAILABLE, imageUrls = emptyList(), createdAt = LocalDateTime.of(2027, 1, 1, 0, 0), updatedAt = null
    )

    private fun inventory(productId: Long, stockQuantity: Int): Inventory =
        Inventory.create(productId = productId, stockQuantity = stockQuantity).withId(productId)
}
