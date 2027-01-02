package com.hoppingmall.product.review.service

import com.hoppingmall.product.product.domain.repository.ProductRepository
import com.hoppingmall.product.review.domain.repository.ReviewRepository
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cache.CacheManager
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.math.BigDecimal
import java.math.RoundingMode

@Service
class ProductReviewSummaryService(
    private val productRepository: ProductRepository,
    private val reviewRepository: ReviewRepository,
    private val cacheManagerProvider: ObjectProvider<CacheManager>
) {

    @Transactional(propagation = Propagation.MANDATORY)
    fun refresh(productId: Long) {
        productRepository.lockIdForUpdate(productId) ?: return
        val reviewCount = reviewRepository.countByProductId(productId)
        val averageRating = reviewRepository.averageRatingByProductId(productId)
            ?.let { BigDecimal(it).setScale(2, RoundingMode.HALF_UP) }
            ?: BigDecimal.ZERO.setScale(2)
        productRepository.updateReviewSummary(productId, reviewCount, averageRating)
        evictProductAfterCommit(productId)
    }

    private fun evictProductAfterCommit(productId: Long) {
        val cache = cacheManagerProvider.getIfAvailable()?.getCache(PRODUCT_CACHE) ?: return
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() {
                cache.evict(productId)
            }
        })
    }

    companion object {
        private const val PRODUCT_CACHE = "product"
    }
}
