package com.hoppingmall.product.product.service

import com.hoppingmall.product.inventory.domain.Inventory
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.service.BucketStockService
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
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

@DisplayName("ProductStockReader")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class ProductStockReaderTest {

    @Mock
    private lateinit var inventoryRepository: InventoryRepository

    @Mock
    private lateinit var bucketStockService: BucketStockService

    @InjectMocks
    private lateinit var reader: ProductStockReader

    @Test
    fun single_모드에서는_재고_행의_수량을_돌려주고_버킷을_읽지_않는다() {
        whenever(inventoryRepository.findAllByProductIdIn(listOf(1L, 2L))).thenReturn(listOf(inventory(1L, 7), inventory(2L, 0)))

        assertThat(reader.stocks(listOf(1L, 2L))).isEqualTo(mapOf(1L to 7, 2L to 0))
        verify(bucketStockService, never()).totalStocks(any())
        verify(bucketStockService, never()).totalStock(any())
    }

    @Test
    fun bucket_모드에서는_재고_행의_수량이_아니라_버킷_합을_돌려준다() {
        whenever(bucketStockService.enabled).thenReturn(true)
        whenever(inventoryRepository.findAllByProductIdIn(listOf(1L, 2L))).thenReturn(listOf(inventory(1L, 100), inventory(2L, 50)))
        whenever(bucketStockService.totalStocks(listOf(1L, 2L))).thenReturn(mapOf(1L to 93, 2L to 0))

        assertThat(reader.stocks(listOf(1L, 2L))).isEqualTo(mapOf(1L to 93, 2L to 0))
    }

    @Test
    fun bucket_모드에서_버킷이_아직_없는_상품은_재고_행의_수량을_돌려준다() {
        whenever(bucketStockService.enabled).thenReturn(true)
        whenever(inventoryRepository.findAllByProductIdIn(listOf(1L, 2L))).thenReturn(listOf(inventory(1L, 100), inventory(2L, 50)))
        whenever(bucketStockService.totalStocks(listOf(1L, 2L))).thenReturn(mapOf(1L to 93))

        assertThat(reader.stocks(listOf(1L, 2L))).isEqualTo(mapOf(1L to 93, 2L to 50))
    }

    @Test
    fun 지워진_재고_행과_재고_행이_없는_상품은_결과에_넣지_않고_버킷도_읽지_않는다() {
        whenever(bucketStockService.enabled).thenReturn(true)
        whenever(inventoryRepository.findAllByProductIdIn(listOf(1L, 2L, 3L)))
            .thenReturn(listOf(inventory(1L, 7), inventory(2L, 5).apply { softDelete() }))
        whenever(bucketStockService.totalStocks(listOf(1L))).thenReturn(mapOf(1L to 4))

        assertThat(reader.stocks(listOf(1L, 2L, 3L))).isEqualTo(mapOf(1L to 4))
    }

    @Test
    fun 같은_상품이_여러_번_와도_한_번만_읽는다() {
        whenever(bucketStockService.enabled).thenReturn(true)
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
        whenever(bucketStockService.enabled).thenReturn(true)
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
        whenever(bucketStockService.enabled).thenReturn(true)
        whenever(bucketStockService.totalStocks(listOf(1L, 2L))).thenReturn(mapOf(1L to 93, 2L to 41))
        whenever(bucketStockService.totalStocks(listOf(1L))).thenReturn(mapOf(1L to 93))

        assertThat(reader.stocksOf(listOf(active, deleted))).isEqualTo(mapOf(1L to 93, 2L to 41))
        assertThat(reader.stockOf(active)).isEqualTo(93)
        verifyNoInteractions(inventoryRepository)
    }

    private fun inventory(productId: Long, stockQuantity: Int): Inventory =
        Inventory.create(productId = productId, stockQuantity = stockQuantity).withId(productId)
}
