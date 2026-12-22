package com.hoppingmall.product.internal

import com.hoppingmall.product.inventory.service.InventoryCommandService
import com.hoppingmall.product.inventory.service.InventoryQueryService
import com.hoppingmall.product.inventory.service.ReserveDeadline
import com.hoppingmall.product.support.TestCacheConfig
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.util.concurrent.atomic.AtomicReference

@DisplayName("single 모드 내부 재고 예약 예산 헤더 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@SpringBootTest(properties = ["spring.main.allow-bean-definition-overriding=true"])
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestCacheConfig::class)
class InternalInventoryReserveBudgetSingleModeTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @MockitoBean
    private lateinit var inventoryCommandService: InventoryCommandService

    @MockitoBean
    private lateinit var inventoryQueryService: InventoryQueryService

    @Value("\${internal.service.token}")
    private lateinit var internalToken: String

    private val seenDeadline = AtomicReference<Long?>(NOT_CALLED)

    @AfterEach
    fun tearDown() {
        ReserveDeadline.clear()
    }

    @Test
    fun single_모드의_기본_설정이면_헤더가_와도_기한이_없다() {
        whenever(inventoryCommandService.batchReserveStock(any())).thenAnswer {
            seenDeadline.set(ReserveDeadline.current())
            mapOf(1L to "rsv-1")
        }

        mockMvc.post("/internal/api/v1/inventory/batch-reserve") {
            contentType = MediaType.APPLICATION_JSON
            content = """[{"productId":1,"quantity":2}]"""
            header("X-Internal-Token", internalToken)
            header(ReserveDeadline.HEADER, "5000")
        }.andExpect { status { isOk() } }

        assertThat(seenDeadline.get()).isNull()
    }

    companion object {
        private const val NOT_CALLED = Long.MIN_VALUE
    }
}
