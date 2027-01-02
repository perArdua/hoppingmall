package com.hoppingmall.product.review.service

import com.hoppingmall.product.product.domain.repository.ProductRepository
import com.hoppingmall.product.review.domain.repository.ReviewRepository
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cache.CacheManager
import java.math.BigDecimal

@DisplayName("ProductReviewSummaryService")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class ProductReviewSummaryServiceTest {

    @Mock
    private lateinit var productRepository: ProductRepository

    @Mock
    private lateinit var reviewRepository: ReviewRepository

    @Mock
    private lateinit var cacheManagerProvider: ObjectProvider<CacheManager>

    private fun service() = ProductReviewSummaryService(productRepository, reviewRepository, cacheManagerProvider)

    @Test
    fun 상품_행이_없으면_집계를_쓰지_않는다() {
        whenever(productRepository.lockIdForUpdate(9L)).thenReturn(null)

        service().refresh(9L)

        verify(productRepository, never()).updateReviewSummary(any(), any(), any())
    }

    @Test
    fun 리뷰가_없으면_리뷰_수_0과_평점_0으로_쓴다() {
        whenever(productRepository.lockIdForUpdate(9L)).thenReturn(9L)
        whenever(reviewRepository.countByProductId(9L)).thenReturn(0L)
        whenever(reviewRepository.averageRatingByProductId(9L)).thenReturn(null)

        service().refresh(9L)

        verify(productRepository).updateReviewSummary(9L, 0L, BigDecimal("0.00"))
    }
}
