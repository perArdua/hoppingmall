package com.hoppingmall.order.shipping.controller

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.service.StockConfirmationWindow
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.shipping.service.ShippingCommandServiceImpl
import com.hoppingmall.order.shipping.service.ShippingQueryService
import com.hoppingmall.order.support.MySqlJpaTestSupport
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.mock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.math.BigDecimal

@DisplayName("배송 등록의 택배사·송장 번호 길이 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@Import(ShippingCommandServiceImpl::class, StockConfirmationWindow::class, ShippingTextLengthMySqlIntegrationTest.TestConfig::class)
class ShippingTextLengthMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var shippingCommandService: ShippingCommandServiceImpl

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @MockitoBean
    private lateinit var transactionalEventPublisher: TransactionalEventPublisher

    @MockitoBean
    private lateinit var paymentQueryPort: PaymentQueryPort

    private val objectMapper: ObjectMapper = Jackson2ObjectMapperBuilder.json()
        .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
        .build()

    private lateinit var mockMvc: MockMvc

    @TestConfiguration
    class TestConfig {
        @Bean
        fun objectMapper(): ObjectMapper = ObjectMapper()
    }

    @BeforeEach
    fun setUp() {
        jdbcTemplate.update("DELETE FROM shippings")
        mockMvc = MockMvcBuilders.standaloneSetup(ShippingController(shippingCommandService, mock<ShippingQueryService>()))
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .setMessageConverters(MappingJackson2HttpMessageConverter(objectMapper))
            .setControllerAdvice(GlobalExceptionHandler(objectMapper))
            .build()
        val principal = UserPrincipal.of(SELLER_ID, "SELLER")
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
    }

    @AfterEach
    fun tearDown() {
        SecurityContextHolder.clearContext()
    }

    @ParameterizedTest
    @ValueSource(strings = ["carrier_name", "tracking_number"])
    fun 택배사나_송장_번호가_256자면_DB에_닿기_전에_400과_필드_오류다(field: String) {
        val orderId = paidOrder()

        mockMvc.post("/api/v1/shipping") {
            contentType = MediaType.APPLICATION_JSON
            content = shippingBody(orderId, mapOf(field to "A".repeat(256)))
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("C001") }
            jsonPath("$.errors.length()") { value(1) }
            jsonPath("$.errors[0].field") { value(field) }
        }
        assertThat(shippingCount()).isZero()
    }

    @ParameterizedTest
    @ValueSource(strings = ["carrier_name", "tracking_number"])
    fun 택배사나_송장_번호가_255자면_등록된다(field: String) {
        val orderId = paidOrder()

        mockMvc.post("/api/v1/shipping") {
            contentType = MediaType.APPLICATION_JSON
            content = shippingBody(orderId, mapOf(field to "가".repeat(255)))
        }.andExpect {
            status { isCreated() }
            jsonPath("$.code") { value("SUCCESS") }
        }
        assertThat(shippingCount()).isOne()
    }

    private fun shippingBody(orderId: Long, override: Map<String, String>): String =
        objectMapper.writeValueAsString(
            mapOf(
                "order_id" to orderId,
                "carrier_name" to "CJ대한통운",
                "tracking_number" to "123456789012",
                "recipient_name" to "홍길동",
                "recipient_phone" to "010-1234-5678",
                "recipient_address" to "서울시 강남구"
            ) + override
        )

    private fun paidOrder(): Long {
        val orderId = orderRepository.saveAndFlush(Order.create(buyerId = BUYER_ID, totalAmount = PRICE)).id!!
        orderItemRepository.saveAndFlush(
            OrderItem.create(
                orderId = orderId, sellerId = SELLER_ID, productId = 100L,
                productName = "상품", productPrice = PRICE, quantity = 1
            )
        )
        jdbcTemplate.update("UPDATE orders SET status = 'PAID' WHERE id = ?", orderId)
        return orderId
    }

    private fun shippingCount(): Long =
        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM shippings", Long::class.java)!!

    companion object {
        private const val BUYER_ID = 10L
        private const val SELLER_ID = 5L
        private val PRICE = BigDecimal("10000")
    }
}
