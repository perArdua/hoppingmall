package com.hoppingmall.order.grpc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.common.grpc.GrpcServerErrorLogInterceptor
import com.hoppingmall.common.grpc.InternalTokenServerInterceptor
import com.hoppingmall.order.OrderServiceApplication
import com.hoppingmall.order.cartItem.domain.repository.CartItemRepository
import com.hoppingmall.order.internal.InternalOrderCloseService
import com.hoppingmall.order.internal.InternalOrderQueryService
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.service.ReservationFence
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.stub.MetadataUtils
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.opentelemetry.api.OpenTelemetry
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration
import net.devh.boot.grpc.server.interceptor.GlobalServerInterceptorRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import org.springframework.dao.DataAccessResourceFailureException
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

@DisplayName("order-service gRPC 서버의 예상 못 한 예외 로그")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcServerErrorLogRegistrationTest {

    private val internalOrderQueryService: InternalOrderQueryService = mock()
    private val orderItemRepository: OrderItemRepository = mock()

    private val contextRunner = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(GrpcServerAutoConfiguration::class.java, GrpcServerFactoryAutoConfiguration::class.java)
        )
        .withPropertyValues(
            "internal.service.token=$TOKEN",
            "grpc.server.port=-1",
            "grpc.server.in-process-name=$SERVER_NAME"
        )
        .withBean(OpenTelemetry::class.java, Supplier { OpenTelemetry.noop() })
        .withBean(InternalOrderQueryService::class.java, Supplier { internalOrderQueryService })
        .withBean(OrderItemRepository::class.java, Supplier { orderItemRepository })
        .withBean(OrderRepository::class.java, Supplier { mock<OrderRepository>() })
        .withBean(ShippingRepository::class.java, Supplier { mock<ShippingRepository>() })
        .withBean(CartItemRepository::class.java, Supplier { mock<CartItemRepository>() })
        .withBean(ReservationFence::class.java, Supplier { mock<ReservationFence>() })
        .withBean(InternalOrderCloseService::class.java, Supplier { mock<InternalOrderCloseService>() })
        .withBean(MeterRegistry::class.java, Supplier { SimpleMeterRegistry() })
        .withInitializer { context -> scanGrpcServerBeans(context as BeanDefinitionRegistry) }

    @Test
    fun 예상_못_한_예외로_끝난_요청을_ERROR로_한_번_남긴다() {
        val failure = DataAccessResourceFailureException("연결 실패")
        whenever(internalOrderQueryService.findOrderSummary(any())).thenThrow(failure)
        whenever(orderItemRepository.findByOrderId(any())).thenThrow(failure)

        val errors = errorsWhile { channel ->
            assertEndsAsUnexpectedFailure { stub(channel).getOrderSummary(REQUEST) }
            assertEndsAsUnexpectedFailure { stub(channel).findOrderItemsByOrderId(REQUEST) }
        }

        assertThat(errors.map { it.formattedMessage }).containsExactly(
            "UnhandledException: method=hoppingmall.order.OrderQueryService/GetOrderSummary, status=INTERNAL, message=연결 실패",
            "UnhandledException: method=hoppingmall.order.OrderQueryService/FindOrderItemsByOrderId, status=INTERNAL, message=연결 실패"
        )
        assertThat(errors.map { it.throwableProxy.className })
            .containsOnly(DataAccessResourceFailureException::class.java.name)
    }

    @Test
    fun 없는_대상과_내부_토큰_불일치는_ERROR로_남기지_않는다() {
        val errors = errorsWhile { channel ->
            assertThat(statusOf { stub(channel).getOrderSummary(REQUEST) }).isEqualTo(Status.Code.NOT_FOUND)
            assertThat(statusOf { stub(channel, "wrong-token").getOrderSummary(REQUEST) }).isEqualTo(Status.Code.UNAUTHENTICATED)
        }

        assertThat(errors).isEmpty()
    }

    private fun errorsWhile(calls: (ManagedChannel) -> Unit): List<ILoggingEvent> {
        val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        contextRunner.run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context.getBean(GlobalServerInterceptorRegistry::class.java).serverInterceptors.first())
                .isInstanceOf(GrpcServerErrorLogInterceptor::class.java)
            val channel = InProcessChannelBuilder.forName(SERVER_NAME).build()
            rootLogger.addAppender(appender)
            try {
                calls(channel)
            } finally {
                rootLogger.detachAppender(appender)
                channel.shutdownNow()
                assertThat(channel.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
            }
        }
        return appender.list.filter { it.level == Level.ERROR }
    }

    private fun scanGrpcServerBeans(registry: BeanDefinitionRegistry) {
        val scanned = OrderServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
        ClassPathBeanDefinitionScanner(registry).apply {
            addExcludeFilter { reader, _ -> !GRPC_SERVER_CLASS.matches(reader.classMetadata.className) }
        }.scan(*scanned)
    }

    private fun assertEndsAsUnexpectedFailure(call: () -> Any) {
        val received = assertThrows<StatusRuntimeException> { call() }
        assertThat(received.status.code).isEqualTo(Status.Code.INTERNAL)
        assertThat(received.trailers!!.get(GrpcErrorTrailers.ERROR_CODE)).isEqualTo("S001")
    }

    private fun statusOf(call: () -> Any): Status.Code =
        assertThrows<StatusRuntimeException> { call() }.status.code

    private fun stub(channel: ManagedChannel, token: String = TOKEN): OrderQueryServiceGrpc.OrderQueryServiceBlockingStub {
        val headers = Metadata().apply { put(InternalTokenServerInterceptor.INTERNAL_TOKEN_KEY, token) }
        return OrderQueryServiceGrpc.newBlockingStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
    }

    private companion object {
        const val TOKEN = "test-internal-token"
        const val SERVER_NAME = "order-error-log-test"
        val REQUEST: OrderIdRequest = OrderIdRequest.newBuilder().setOrderId(7L).build()
        val GRPC_SERVER_CLASS = Regex(""".+\.grpc\.(?!\w*(Adapter|RetryConfig)$)\w+""")
    }
}
