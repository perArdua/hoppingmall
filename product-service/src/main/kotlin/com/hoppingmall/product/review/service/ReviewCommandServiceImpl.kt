package com.hoppingmall.product.review.service

import com.hoppingmall.product.common.file.UploadedImageLinker
import com.hoppingmall.product.review.port.OrderQueryPort
import com.hoppingmall.product.product.domain.repository.ProductStatisticsRepository
import com.hoppingmall.product.review.domain.Review
import com.hoppingmall.product.review.domain.repository.ReviewRepository
import com.hoppingmall.product.review.dto.request.ReviewCreateRequest
import com.hoppingmall.product.review.dto.request.ReviewUpdateRequest
import com.hoppingmall.product.review.dto.response.ReviewResponse
import com.hoppingmall.product.review.exception.ReviewAccessDeniedException
import com.hoppingmall.product.review.exception.ReviewAlreadyExistsException
import com.hoppingmall.product.review.exception.ReviewException
import com.hoppingmall.product.review.exception.ReviewNotFoundException
import com.hoppingmall.product.review.exception.code.ReviewErrorCode
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
class ReviewCommandServiceImpl(
    private val reviewRepository: ReviewRepository,
    private val orderQueryPort: OrderQueryPort,
    private val productStatisticsRepository: ProductStatisticsRepository,
    private val productReviewSummaryService: ProductReviewSummaryService,
    private val uploadedImageLinker: UploadedImageLinker
) : ReviewCommandService {

    override fun createReview(buyerId: Long, request: ReviewCreateRequest): ReviewResponse {
        val orderItemInfo = orderQueryPort.findOrderItemById(request.orderItemId)
            ?: throw ReviewException(ReviewErrorCode.REVIEW_INVALID_ORDER_ITEM)

        val ownerId = orderItemInfo.buyerId
        if (ownerId != null && ownerId != buyerId) {
            throw ReviewAccessDeniedException()
        }

        if (!orderQueryPort.isDelivered(orderItemInfo.orderId, buyerId, orderItemInfo.id)) {
            throw ReviewException(ReviewErrorCode.REVIEW_ORDER_NOT_DELIVERED)
        }

        if (reviewRepository.existsByOrderItemId(request.orderItemId)) {
            throw ReviewAlreadyExistsException()
        }

        linkImage(buyerId, request.imageUrl)

        val review = Review.create(
            buyerId = buyerId,
            orderItemId = request.orderItemId,
            productId = orderItemInfo.productId,
            rating = request.rating,
            content = request.content,
            imageUrl = request.imageUrl
        )
        reviewRepository.deleteSoftDeletedByOrderItemId(request.orderItemId)
        val savedReview = try {
            reviewRepository.save(review)
        } catch (e: DataIntegrityViolationException) {
            throw ReviewAlreadyExistsException()
        }

        updateProductReviewStats(orderItemInfo.productId)

        return ReviewResponse.from(savedReview)
    }

    override fun updateReview(reviewId: Long, buyerId: Long, request: ReviewUpdateRequest): ReviewResponse {
        val review = reviewRepository.findNullableById(reviewId)
            ?: throw ReviewNotFoundException()

        if (review.buyerId != buyerId) {
            throw ReviewAccessDeniedException()
        }

        val imageUrl = when {
            request.imageUrl == null -> review.imageUrl
            request.imageUrl.isBlank() -> null
            else -> request.imageUrl
        }
        linkImage(buyerId, imageUrl, review.imageUrl)

        review.update(
            rating = request.rating,
            content = request.content,
            imageUrl = imageUrl
        )

        updateProductReviewStats(review.productId)

        return ReviewResponse.from(review)
    }

    override fun deleteReview(reviewId: Long, buyerId: Long) {
        val review = reviewRepository.findNullableById(reviewId)
            ?: throw ReviewNotFoundException()

        if (review.buyerId != buyerId) {
            throw ReviewAccessDeniedException()
        }

        review.softDelete()

        updateProductReviewStats(review.productId)
    }

    private fun linkImage(buyerId: Long, imageUrl: String?, currentUrl: String? = null) {
        if (imageUrl == null || imageUrl == currentUrl) return
        uploadedImageLinker.attach(buyerId, listOf(imageUrl))
    }

    private fun updateProductReviewStats(productId: Long) {
        updateStatisticsReviewStats(productId)
        productReviewSummaryService.refresh(productId)
    }

    private fun updateStatisticsReviewStats(productId: Long) {
        val stats = productStatisticsRepository.findByProductIdForUpdate(productId) ?: return

        val avgRating = reviewRepository.averageRatingByProductId(productId)
            ?.let { BigDecimal(it).setScale(2, RoundingMode.HALF_UP) }
            ?: BigDecimal.ZERO
        val reviewCount = reviewRepository.countByProductId(productId)

        stats.updateReviewStats(avgRating, reviewCount)
    }
}
