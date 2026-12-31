package com.hoppingmall.order.grpc

import com.hoppingmall.product.grpc.BatchConfirmReservationsResponse
import com.hoppingmall.product.grpc.BatchReserveStockRequest
import com.hoppingmall.product.grpc.BatchReserveStockResponse
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import java.nio.channels.ClosedChannelException

@DisplayName("재고 명령을 보내는 순간 연결이 닫혔을 때")
@DisplayNameGeneration(ReplaceUnderscores::class)
@SpringBootTest(
    classes = [InventoryCommandClosedConnectionTest.TestConfig::class],
    webEnvironment = SpringBootTest.WebEnvironment.NONE
)
@ImportAutoConfiguration(AopAutoConfiguration::class, CircuitBreakerAutoConfiguration::class, RetryAutoConfiguration::class)
class InventoryCommandClosedConnectionTest {

    @Autowired
    private lateinit var adapter: GrpcInventoryCommandAdapter

    @Autowired
    private lateinit var stub: InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub

    @Autowired
    private lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    @BeforeEach
    fun setUp() {
        Mockito.reset(stub)
        whenever(stub.withDeadlineAfter(any(), any())).thenReturn(stub)
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @Test
    fun 예약은_같은_요청_키로_한_번_다시_보낸다() {
        whenever(stub.batchReserveStock(any())).thenThrow(closedWhileWriting()).thenReturn(RESERVED)

        assertThat(adapter.batchReserveStock(ITEMS)).isEqualTo(mapOf(100L to "rsv-1"))

        val requests = argumentCaptor<BatchReserveStockRequest>()
        verify(stub, times(2)).batchReserveStock(requests.capture())
        assertThat(requests.firstValue.requestKey).isNotBlank()
        assertThat(requests.secondValue).isEqualTo(requests.firstValue)
    }

    @Test
    fun 예약은_다시_보내도_닫히면_두_번에서_멈춘다() {
        whenever(stub.batchReserveStock(any())).thenThrow(closedWhileWriting())

        assertThat(catchThrowable { adapter.batchReserveStock(ITEMS) }).isInstanceOf(StatusRuntimeException::class.java)

        verify(stub, times(2)).batchReserveStock(any())
    }

    @Test
    fun 확정은_모두_합쳐_세_번까지_보낸다() {
        whenever(stub.batchConfirmReservations(any()))
            .thenThrow(closedWhileWriting()).thenThrow(closedWhileWriting()).thenReturn(CONFIRMED)
        assertThat(adapter.confirmReservations(IDS)).isTrue()
        verify(stub, times(3)).batchConfirmReservations(any())

        setUp()
        whenever(stub.batchConfirmReservations(any())).thenThrow(closedWhileWriting())
        assertThat(catchThrowable { adapter.confirmReservations(IDS) }).isInstanceOf(StatusRuntimeException::class.java)
        verify(stub, times(3)).batchConfirmReservations(any())
    }

    @Test
    fun 취소와_증가는_다시_보내지_않는다() {
        whenever(stub.batchCancelReservations(any())).thenThrow(closedWhileWriting())
        whenever(stub.batchCancelConfirmedReservations(any())).thenThrow(closedWhileWriting())
        whenever(stub.increaseStock(any())).thenThrow(closedWhileWriting())

        assertThat(catchThrowable { adapter.cancelReservations(IDS) }).isInstanceOf(StatusRuntimeException::class.java)
        assertThat(catchThrowable { adapter.cancelConfirmedReservations(IDS) }).isInstanceOf(StatusRuntimeException::class.java)
        assertThat(catchThrowable { adapter.increaseStock(100L, 1, "key-1") }).isInstanceOf(StatusRuntimeException::class.java)

        verify(stub, times(1)).batchCancelReservations(any())
        verify(stub, times(1)).batchCancelConfirmedReservations(any())
        verify(stub, times(1)).increaseStock(any())
    }

    @Test
    fun 원인이_입출력_오류가_아닌_UNKNOWN은_예약도_확정도_다시_보내지_않는다() {
        whenever(stub.batchReserveStock(any())).thenThrow(StatusRuntimeException(Status.UNKNOWN))
        whenever(stub.batchConfirmReservations(any())).thenThrow(StatusRuntimeException(Status.UNKNOWN))

        assertThat(catchThrowable { adapter.batchReserveStock(ITEMS) }).isInstanceOf(StatusRuntimeException::class.java)
        assertThat(catchThrowable { adapter.confirmReservations(IDS) }).isInstanceOf(StatusRuntimeException::class.java)

        verify(stub, times(1)).batchReserveStock(any())
        verify(stub, times(1)).batchConfirmReservations(any())
    }

    private fun closedWhileWriting() = StatusRuntimeException(Status.UNKNOWN.withCause(ClosedChannelException()))

    @Configuration(proxyBeanMethods = false)
    @Import(GrpcInventoryCommandAdapter::class)
    class TestConfig {
        @Bean
        fun inventoryCommandStub(): InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub = mock()
    }

    private companion object {
        val ITEMS = listOf(100L to 2)
        val IDS = listOf("rsv-1")
        val RESERVED: BatchReserveStockResponse = BatchReserveStockResponse.newBuilder().apply {
            reservedBuilder.addReservationsBuilder().setProductId(100L).setReservationId("rsv-1")
        }.build()
        val CONFIRMED: BatchConfirmReservationsResponse = BatchConfirmReservationsResponse.newBuilder()
            .setConfirmed(BatchConfirmReservationsResponse.Confirmed.getDefaultInstance())
            .build()
    }
}
