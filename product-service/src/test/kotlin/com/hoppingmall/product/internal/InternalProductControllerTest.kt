package com.hoppingmall.product.internal

import com.hoppingmall.product.product.domain.ProductImage
import com.hoppingmall.product.product.domain.repository.ProductImageRepository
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
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus

@DisplayName("InternalProductController")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class InternalProductControllerTest {

    @Mock
    private lateinit var productImageRepository: ProductImageRepository

    @InjectMocks
    private lateinit var controller: InternalProductController

    @Test
    fun 상품_이미지_URL을_조회한다() {
        val image = ProductImage.create(productId = 1L, imageUrl = "http://img.jpg", sortOrder = 0).withId(1L)

        whenever(productImageRepository.findByProductIdOrderBySortOrder(1L)).thenReturn(listOf(image))

        val result = controller.getProductImageUrl(1L)

        assertThat(result.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(result.body).isEqualTo("http://img.jpg")
    }

    @Test
    fun 이미지가_없는_상품의_이미지_URL_조회_시_빈_문자열을_반환한다() {
        whenever(productImageRepository.findByProductIdOrderBySortOrder(1L)).thenReturn(emptyList())

        val result = controller.getProductImageUrl(1L)

        assertThat(result.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(result.body).isEmpty()
    }
}
