package com.hoppingmall.product.internal

import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.product.common.web.InventoryBusyExceptionHandler
import com.hoppingmall.product.internal.service.AppliedRequestKeyGuard
import com.hoppingmall.product.inventory.domain.repository.InventoryBucketLocker
import com.hoppingmall.product.inventory.domain.repository.InventoryBucketRepository
import com.hoppingmall.product.inventory.exception.InventoryBudgetExceededException
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.service.BucketStockService
import com.hoppingmall.product.inventory.service.InventoryCommandService
import com.hoppingmall.product.inventory.service.ReserveDeadline
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.util.concurrent.atomic.AtomicReference

@DisplayName("내부 재고 예약 예산 헤더 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class InternalInventoryReserveBudgetTest {

    private val inventoryCommandService = mock<InventoryCommandService>()

    private val contextRunner = ApplicationContextRunner()
        .withBean(InventoryCommandService::class.java, { inventoryCommandService })
        .withBean(AppliedRequestKeyGuard::class.java, { mock<AppliedRequestKeyGuard>() })
        .withBean(InventoryBucketRepository::class.java, { mock<InventoryBucketRepository>() })
        .withBean(InventoryBucketLocker::class.java, { mock<InventoryBucketLocker>() })
        .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
        .withUserConfiguration(BucketStockService::class.java, InternalInventoryController::class.java)

    private val seenDeadline = AtomicReference<Long?>(NOT_CALLED)

    @AfterEach
    fun tearDown() {
        ReserveDeadline.clear()
    }

    @Test
    fun 헤더가_있으면_받은_시각에_예산을_더한_기한이_설정된다() = inBucketMode { mockMvc ->
        captureDeadlineOnBatchReserve()
        val before = System.currentTimeMillis()

        mockMvc.batchReserve(budgetHeader = "5000").andExpect { status { isOk() } }

        val after = System.currentTimeMillis()
        assertThat(seenDeadline.get()).isNotNull()
        assertThat(seenDeadline.get()!!).isBetween(before + 5000, after + 5000)
    }

    @Test
    fun 방식_값이_대문자_BUCKET이어도_헤더가_있으면_기한이_설정된다() = inMode("BUCKET") { mockMvc ->
        captureDeadlineOnBatchReserve()
        val before = System.currentTimeMillis()

        mockMvc.batchReserve(budgetHeader = "5000").andExpect { status { isOk() } }

        val after = System.currentTimeMillis()
        assertThat(seenDeadline.get()).isNotNull()
        assertThat(seenDeadline.get()!!).isBetween(before + 5000, after + 5000)
    }

    @Test
    fun single_모드의_기본_설정이면_헤더가_와도_기한이_없다() = inSingleModeByDefault { mockMvc ->
        captureDeadlineOnBatchReserve()

        mockMvc.batchReserve(budgetHeader = "5000").andExpect { status { isOk() } }

        assertThat(seenDeadline.get()).isNull()
    }

    @Test
    fun 헤더가_없거나_0_이하이면_기한이_없다() = inBucketMode { mockMvc ->
        captureDeadlineOnBatchReserve()

        listOf(null, "0", "-5").forEach { header ->
            seenDeadline.set(NOT_CALLED)

            mockMvc.batchReserve(budgetHeader = header).andExpect { status { isOk() } }

            assertThat(seenDeadline.get()).describedAs("header=%s", header).isNull()
        }
    }

    @Test
    fun 요청이_예외로_끝나도_기한은_정리되어_다음_요청에_남지_않는다() = inBucketMode { mockMvc ->
        whenever(inventoryCommandService.batchReserveStock(any())).thenAnswer {
            seenDeadline.set(ReserveDeadline.current())
            throw InventoryBusyException()
        }

        mockMvc.batchReserve(budgetHeader = "5000").andExpect { status { isTooManyRequests() } }

        assertThat(seenDeadline.get()).isNotNull()
        assertThat(ReserveDeadline.current()).isNull()

        captureDeadlineOnBatchReserve()
        seenDeadline.set(NOT_CALLED)

        mockMvc.batchReserve(budgetHeader = null).andExpect { status { isOk() } }

        assertThat(seenDeadline.get()).isNull()
    }

    @Test
    fun 요청이_정상으로_끝나도_기한은_정리된다() = inBucketMode { mockMvc ->
        captureDeadlineOnBatchReserve()

        mockMvc.batchReserve(budgetHeader = "5000").andExpect { status { isOk() } }

        assertThat(seenDeadline.get()).isNotNull()
        assertThat(ReserveDeadline.current()).isNull()
    }

    @Test
    fun 단건_예약_엔드포인트는_예산_헤더를_읽지_않는다() = inBucketMode { mockMvc ->
        whenever(inventoryCommandService.reserveStock(1L, 2)).thenAnswer {
            seenDeadline.set(ReserveDeadline.current())
            "rsv-1"
        }

        mockMvc.post("/internal/api/v1/inventory/1/reserve") {
            param("quantity", "2")
            header(ReserveDeadline.HEADER, "5000")
        }.andExpect { status { isOk() } }

        assertThat(seenDeadline.get()).isNull()
    }

    @Test
    fun 예산_초과로_거절되면_429와_INV006을_응답한다() = inBucketMode { mockMvc ->
        whenever(inventoryCommandService.batchReserveStock(any())).thenThrow(InventoryBudgetExceededException())

        mockMvc.batchReserve(budgetHeader = "5000").andExpect {
            status { isTooManyRequests() }
            jsonPath("$.code") { value("INV006") }
        }
    }

    private fun inBucketMode(test: (MockMvc) -> Unit) = inMode("bucket", test)

    private fun inMode(mode: String, test: (MockMvc) -> Unit) =
        withController(contextRunner.withPropertyValues("inventory.mode=$mode", "inventory.link-check.enabled=true"), test)

    private fun inSingleModeByDefault(test: (MockMvc) -> Unit) = withController(contextRunner, test)

    private fun withController(runner: ApplicationContextRunner, test: (MockMvc) -> Unit) {
        runner.run { context ->
            assertThat(context).hasNotFailed()
            test(
                MockMvcBuilders.standaloneSetup(context.getBean(InternalInventoryController::class.java))
                    .setControllerAdvice(InventoryBusyExceptionHandler(), GlobalExceptionHandler())
                    .build()
            )
        }
    }

    private fun MockMvc.batchReserve(budgetHeader: String?) =
        post("/internal/api/v1/inventory/batch-reserve") {
            contentType = MediaType.APPLICATION_JSON
            content = """[{"productId":1,"quantity":2}]"""
            if (budgetHeader != null) header(ReserveDeadline.HEADER, budgetHeader)
        }

    private fun captureDeadlineOnBatchReserve() {
        whenever(inventoryCommandService.batchReserveStock(any())).thenAnswer {
            seenDeadline.set(ReserveDeadline.current())
            mapOf(1L to "rsv-1")
        }
    }

    companion object {
        private const val NOT_CALLED = Long.MIN_VALUE
    }
}
