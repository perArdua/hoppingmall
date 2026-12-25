package com.hoppingmall.order.grpc

import com.hoppingmall.order.cartItem.domain.repository.CartItemRepository
import com.hoppingmall.order.cartItem.dto.CartAggregation as CartAggregationRow
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.InjectMocks
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.whenever

@DisplayName("GrpcCartItemQueryService")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class GrpcCartItemQueryServiceTest {

    @Mock
    private lateinit var cartItemRepository: CartItemRepository

    @InjectMocks
    private lateinit var service: GrpcCartItemQueryService

    @Test
    fun 장바구니_상품별_구매자수_집계를_돌려준다() {
        whenever(cartItemRepository.aggregateCartByProduct()).thenReturn(listOf(row(100L, 5L), row(200L, 3L)))

        val response = runBlocking { service.aggregateCartByProduct(Empty.getDefaultInstance()) }

        assertThat(response.aggregationsList.map { it.productId to it.buyerCount })
            .containsExactly(100L to 5L, 200L to 3L)
    }

    @Test
    fun 장바구니_집계가_없으면_빈_응답을_돌려준다() {
        whenever(cartItemRepository.aggregateCartByProduct()).thenReturn(emptyList())

        val response = runBlocking { service.aggregateCartByProduct(Empty.getDefaultInstance()) }

        assertThat(response.aggregationsList).isEmpty()
    }

    private fun row(productId: Long, buyerCount: Long) = object : CartAggregationRow {
        override fun getProductId(): Long = productId
        override fun getBuyerCount(): Long = buyerCount
    }
}
