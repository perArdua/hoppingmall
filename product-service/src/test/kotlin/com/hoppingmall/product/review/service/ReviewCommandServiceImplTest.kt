package com.hoppingmall.product.review.service

import com.hoppingmall.product.common.file.UploadedImageLinker
import com.hoppingmall.product.common.file.exception.FileException
import com.hoppingmall.product.common.file.exception.UnregisteredImageException
import com.hoppingmall.product.product.domain.ProductStatistics
import com.hoppingmall.product.product.domain.repository.ProductStatisticsRepository
import com.hoppingmall.product.review.domain.Review
import com.hoppingmall.product.review.domain.repository.ReviewRepository
import com.hoppingmall.product.review.dto.request.ReviewCreateRequest
import com.hoppingmall.product.review.dto.request.ReviewUpdateRequest
import com.hoppingmall.product.review.exception.ReviewAccessDeniedException
import com.hoppingmall.product.review.exception.ReviewAlreadyExistsException
import com.hoppingmall.product.review.exception.ReviewException
import com.hoppingmall.product.review.exception.ReviewNotFoundException
import com.hoppingmall.product.review.exception.code.ReviewErrorCode
import com.hoppingmall.product.review.port.OrderItemInfo
import com.hoppingmall.product.review.port.OrderQueryPort
import com.hoppingmall.product.support.withId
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
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.math.BigDecimal

@DisplayName("ReviewCommandServiceImpl")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class ReviewCommandServiceImplTest {

    @Mock
    private lateinit var reviewRepository: ReviewRepository

    @Mock
    private lateinit var orderQueryPort: OrderQueryPort

    @Mock
    private lateinit var productStatisticsRepository: ProductStatisticsRepository

    @Mock
    private lateinit var productReviewSummaryService: ProductReviewSummaryService

    @Mock
    private lateinit var uploadedImageLinker: UploadedImageLinker

    @InjectMocks
    private lateinit var service: ReviewCommandServiceImpl

    private val orderItemInfo = OrderItemInfo(
        id = 100L, orderId = 10L, sellerId = 1L, productId = 1L,
        productName = "테스트", productPrice = BigDecimal("10000"),
        quantity = 1, totalPrice = BigDecimal("10000")
    )

    @Test
    fun 리뷰를_생성한다() {
        val request = ReviewCreateRequest(orderItemId = 100L, rating = 5, content = "좋아요")
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요"
        ).withId(1L)

        whenever(orderQueryPort.findOrderItemById(100L)).thenReturn(orderItemInfo)
        whenever(orderQueryPort.isDelivered(10L, 1L, 100L)).thenReturn(true)
        whenever(reviewRepository.existsByOrderItemId(100L)).thenReturn(false)
        whenever(reviewRepository.save(any<Review>())).thenReturn(review)
        whenever(productStatisticsRepository.findByProductIdForUpdate(1L)).thenReturn(null)

        val result = service.createReview(1L, request)

        assertThat(result.rating).isEqualTo(5)
    }

    @Test
    fun 주문_상품이_없으면_리뷰_생성_시_예외를_발생시킨다() {
        val request = ReviewCreateRequest(orderItemId = 999L, rating = 5, content = "좋아요")

        whenever(orderQueryPort.findOrderItemById(999L)).thenReturn(null)

        assertThatThrownBy { service.createReview(1L, request) }
            .isInstanceOf(ReviewException::class.java)
    }

    @Test
    fun 배송_미완료_시_리뷰_생성_예외를_발생시킨다() {
        val request = ReviewCreateRequest(orderItemId = 100L, rating = 5, content = "좋아요")

        whenever(orderQueryPort.findOrderItemById(100L)).thenReturn(orderItemInfo)
        whenever(orderQueryPort.isDelivered(10L, 1L, 100L)).thenReturn(false)

        assertThatThrownBy { service.createReview(1L, request) }
            .isInstanceOf(ReviewException::class.java)
    }

    @Test
    fun 남의_주문_상품이면_배송_여부를_보기_전에_403_REV004로_막는다() {
        val request = ReviewCreateRequest(orderItemId = 100L, rating = 5, content = "남의 주문에 쓰는 리뷰")

        whenever(orderQueryPort.findOrderItemById(100L)).thenReturn(orderItemInfo.copy(buyerId = 2L))

        assertThatThrownBy { service.createReview(1L, request) }
            .isInstanceOf(ReviewAccessDeniedException::class.java)
        verify(orderQueryPort, never()).isDelivered(any(), any(), any())
        verify(reviewRepository, never()).save(any<Review>())
    }

    @Test
    fun 내_주문이지만_배송_완료_전이면_400_REV003이다() {
        val request = ReviewCreateRequest(orderItemId = 100L, rating = 5, content = "아직 받지 못한 상품")

        whenever(orderQueryPort.findOrderItemById(100L)).thenReturn(orderItemInfo.copy(buyerId = 1L))
        whenever(orderQueryPort.isDelivered(10L, 1L, 100L)).thenReturn(false)

        assertThatThrownBy { service.createReview(1L, request) }
            .isInstanceOf(ReviewException::class.java)
            .extracting("errorCode").isEqualTo(ReviewErrorCode.REVIEW_ORDER_NOT_DELIVERED)
    }

    @Test
    fun 이미_리뷰가_존재하면_예외를_발생시킨다() {
        val request = ReviewCreateRequest(orderItemId = 100L, rating = 5, content = "좋아요")

        whenever(orderQueryPort.findOrderItemById(100L)).thenReturn(orderItemInfo)
        whenever(orderQueryPort.isDelivered(10L, 1L, 100L)).thenReturn(true)
        whenever(reviewRepository.existsByOrderItemId(100L)).thenReturn(true)

        assertThatThrownBy { service.createReview(1L, request) }
            .isInstanceOf(ReviewAlreadyExistsException::class.java)
    }

    @Test
    fun 리뷰를_수정한다() {
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요"
        ).withId(1L)
        val request = ReviewUpdateRequest(rating = 3, content = "보통", imageUrl = null)

        whenever(reviewRepository.findNullableById(1L)).thenReturn(review)
        whenever(productStatisticsRepository.findByProductIdForUpdate(1L)).thenReturn(null)

        val result = service.updateReview(1L, 1L, request)

        assertThat(result.rating).isEqualTo(3)
    }

    @Test
    fun 존재하지_않는_리뷰_수정_시_예외를_발생시킨다() {
        val request = ReviewUpdateRequest(rating = 3, content = "보통", imageUrl = null)

        whenever(reviewRepository.findNullableById(999L)).thenReturn(null)

        assertThatThrownBy { service.updateReview(999L, 1L, request) }
            .isInstanceOf(ReviewNotFoundException::class.java)
    }

    @Test
    fun 다른_사용자의_리뷰_수정_시_예외를_발생시킨다() {
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요"
        ).withId(1L)
        val request = ReviewUpdateRequest(rating = 3, content = "보통", imageUrl = null)

        whenever(reviewRepository.findNullableById(1L)).thenReturn(review)

        assertThatThrownBy { service.updateReview(1L, 999L, request) }
            .isInstanceOf(ReviewAccessDeniedException::class.java)
    }

    @Test
    fun 리뷰를_삭제한다() {
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요"
        ).withId(1L)

        whenever(reviewRepository.findNullableById(1L)).thenReturn(review)
        whenever(productStatisticsRepository.findByProductIdForUpdate(1L)).thenReturn(null)

        service.deleteReview(1L, 1L)

        assertThat(review.deletedAt).isNotNull()
    }

    @Test
    fun 존재하지_않는_리뷰_삭제_시_예외를_발생시킨다() {
        whenever(reviewRepository.findNullableById(999L)).thenReturn(null)

        assertThatThrownBy { service.deleteReview(999L, 1L) }
            .isInstanceOf(ReviewNotFoundException::class.java)
    }

    @Test
    fun 다른_사용자의_리뷰_삭제_시_예외를_발생시킨다() {
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요"
        ).withId(1L)

        whenever(reviewRepository.findNullableById(1L)).thenReturn(review)

        assertThatThrownBy { service.deleteReview(1L, 999L) }
            .isInstanceOf(ReviewAccessDeniedException::class.java)
    }

    @Test
    fun 리뷰_생성_후_통계를_업데이트한다() {
        val request = ReviewCreateRequest(orderItemId = 100L, rating = 5, content = "좋아요")
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요"
        ).withId(1L)
        val stats = ProductStatistics.create(
            productId = 1L, productName = "테스트", sellerId = 1L, categoryId = 1L
        ).withId(1L)

        whenever(orderQueryPort.findOrderItemById(100L)).thenReturn(orderItemInfo)
        whenever(orderQueryPort.isDelivered(10L, 1L, 100L)).thenReturn(true)
        whenever(reviewRepository.existsByOrderItemId(100L)).thenReturn(false)
        whenever(reviewRepository.save(any<Review>())).thenReturn(review)
        whenever(productStatisticsRepository.findByProductIdForUpdate(1L)).thenReturn(stats)
        whenever(reviewRepository.averageRatingByProductId(1L)).thenReturn(4.5)
        whenever(reviewRepository.countByProductId(1L)).thenReturn(10)

        service.createReview(1L, request)

        assertThat(stats.averageRating).isEqualByComparingTo(BigDecimal("4.50"))
        assertThat(stats.reviewCount).isEqualTo(10)
    }

    @Test
    fun 리뷰를_생성하면_상품의_리뷰_집계를_다시_센다() {
        val request = ReviewCreateRequest(orderItemId = 100L, rating = 5, content = "좋아요")
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요"
        ).withId(1L)

        whenever(orderQueryPort.findOrderItemById(100L)).thenReturn(orderItemInfo)
        whenever(orderQueryPort.isDelivered(10L, 1L, 100L)).thenReturn(true)
        whenever(reviewRepository.existsByOrderItemId(100L)).thenReturn(false)
        whenever(reviewRepository.save(any<Review>())).thenReturn(review)

        service.createReview(1L, request)

        verify(productReviewSummaryService).refresh(1L)
    }

    @Test
    fun 리뷰를_수정하거나_지우면_상품의_리뷰_집계를_다시_센다() {
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 7L,
            rating = 5, content = "좋아요"
        ).withId(1L)

        whenever(reviewRepository.findNullableById(1L)).thenReturn(review)

        service.updateReview(1L, 1L, ReviewUpdateRequest(rating = 2, content = "바뀐 리뷰 내용입니다"))
        service.deleteReview(1L, 1L)

        verify(productReviewSummaryService, times(2)).refresh(7L)
    }

    @Test
    fun 이미지_없이_리뷰를_쓰면_업로드_기록을_보지_않는다() {
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요"
        ).withId(1L)
        whenever(orderQueryPort.findOrderItemById(100L)).thenReturn(orderItemInfo)
        whenever(orderQueryPort.isDelivered(10L, 1L, 100L)).thenReturn(true)
        whenever(reviewRepository.existsByOrderItemId(100L)).thenReturn(false)
        whenever(reviewRepository.save(any<Review>())).thenReturn(review)

        service.createReview(1L, ReviewCreateRequest(orderItemId = 100L, rating = 5, content = "좋아요"))

        verifyNoInteractions(uploadedImageLinker)
    }

    @Test
    fun 리뷰_이미지는_쓴_사람의_업로드로_연결한다() {
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요", imageUrl = IMAGE_URL
        ).withId(1L)
        whenever(orderQueryPort.findOrderItemById(100L)).thenReturn(orderItemInfo)
        whenever(orderQueryPort.isDelivered(10L, 1L, 100L)).thenReturn(true)
        whenever(reviewRepository.existsByOrderItemId(100L)).thenReturn(false)
        whenever(reviewRepository.save(any<Review>())).thenReturn(review)

        service.createReview(1L, ReviewCreateRequest(orderItemId = 100L, rating = 5, content = "좋아요", imageUrl = IMAGE_URL))

        verify(uploadedImageLinker).attach(1L, listOf(IMAGE_URL))
    }

    @Test
    fun 연결할_수_없는_이미지_주소면_리뷰를_저장하지_않고_F009() {
        whenever(orderQueryPort.findOrderItemById(100L)).thenReturn(orderItemInfo)
        whenever(orderQueryPort.isDelivered(10L, 1L, 100L)).thenReturn(true)
        whenever(reviewRepository.existsByOrderItemId(100L)).thenReturn(false)
        doThrow(UnregisteredImageException()).whenever(uploadedImageLinker).attach(1L, listOf(EXTERNAL_URL))

        assertThatThrownBy {
            service.createReview(1L, ReviewCreateRequest(orderItemId = 100L, rating = 5, content = "좋아요", imageUrl = EXTERNAL_URL))
        }.isInstanceOf(FileException::class.java)
            .extracting("errorCode.code").isEqualTo("F009")
        verify(reviewRepository, never()).save(any<Review>())
    }

    @Test
    fun 수정에서_바뀐_이미지만_연결을_확인한다() {
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요", imageUrl = EXTERNAL_URL
        ).withId(1L)
        whenever(reviewRepository.findNullableById(1L)).thenReturn(review)

        service.updateReview(1L, 1L, ReviewUpdateRequest(rating = 4, content = "그대로 둔 이미지", imageUrl = EXTERNAL_URL))
        verifyNoInteractions(uploadedImageLinker)

        service.updateReview(1L, 1L, ReviewUpdateRequest(rating = 4, content = "새로 올린 이미지", imageUrl = IMAGE_URL))
        verify(uploadedImageLinker).attach(1L, listOf(IMAGE_URL))
        assertThat(review.imageUrl).isEqualTo(IMAGE_URL)
    }

    @Test
    fun 수정에서_image_url을_보내지_않으면_지금_이미지를_그대로_둔다() {
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요", imageUrl = IMAGE_URL
        ).withId(1L)
        whenever(reviewRepository.findNullableById(1L)).thenReturn(review)

        val result = service.updateReview(1L, 1L, ReviewUpdateRequest(rating = 4, content = "별점만 바꿉니다"))

        assertThat(review.imageUrl).isEqualTo(IMAGE_URL)
        assertThat(result.imageUrl).isEqualTo(IMAGE_URL)
        assertThat(result.rating).isEqualTo(4)
        verifyNoInteractions(uploadedImageLinker)
    }

    @Test
    fun 수정에서_image_url을_빈_문자열로_보내면_이미지를_지운다() {
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요", imageUrl = IMAGE_URL
        ).withId(1L)
        whenever(reviewRepository.findNullableById(1L)).thenReturn(review)

        val result = service.updateReview(1L, 1L, ReviewUpdateRequest(rating = 4, content = "사진을 내립니다", imageUrl = ""))

        assertThat(review.imageUrl).isNull()
        assertThat(result.imageUrl).isNull()
        verifyNoInteractions(uploadedImageLinker)
    }

    @Test
    fun 남의_리뷰는_이미지를_확인하기_전에_막는다() {
        val review = Review.create(
            buyerId = 1L, orderItemId = 100L, productId = 1L,
            rating = 5, content = "좋아요"
        ).withId(1L)
        whenever(reviewRepository.findNullableById(1L)).thenReturn(review)

        assertThatThrownBy {
            service.updateReview(1L, 999L, ReviewUpdateRequest(rating = 4, content = "남의 리뷰 수정", imageUrl = IMAGE_URL))
        }.isInstanceOf(ReviewAccessDeniedException::class.java)
        verifyNoInteractions(uploadedImageLinker)
    }

    companion object {
        private const val IMAGE_URL = "http://localhost:9000/hoppingmall-product/review/images/a.jpg"
        private const val EXTERNAL_URL = "https://tracker.example.com/pixel.gif"
    }
}
