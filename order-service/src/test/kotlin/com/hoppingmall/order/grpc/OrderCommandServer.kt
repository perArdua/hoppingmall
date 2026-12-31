package com.hoppingmall.order.grpc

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
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.stub.MetadataUtils
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.opentelemetry.api.OpenTelemetry
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration
import org.mockito.kotlin.mock
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.core.type.classreading.CachingMetadataReaderFactory
import java.util.UUID
import java.util.function.Supplier

class OrderCommandServer(private val internalOrderCloseService: InternalOrderCloseService) : AutoCloseable {

    private val meterRegistry = SimpleMeterRegistry()

    private val name = "order-command-${UUID.randomUUID()}"

    private val context: ConfigurableApplicationContext = SpringApplicationBuilder(TestConfig::class.java)
        .web(WebApplicationType.NONE)
        .initializers(ApplicationContextInitializer<GenericApplicationContext>(::registerGrpcBeans))
        .run(
            "--internal.service.token=$TOKEN",
            "--grpc.server.port=-1",
            "--grpc.server.in-process-name=$name"
        )

    private val channel: ManagedChannel = InProcessChannelBuilder.forName(name).build()

    fun close(orderId: Long, token: String? = TOKEN): CloseOrderResponse {
        val headers = Metadata().apply { token?.let { put(InternalTokenServerInterceptor.INTERNAL_TOKEN_KEY, it) } }
        return OrderCommandServiceGrpc.newBlockingStub(channel)
            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
            .closeOrder(closeOrderRequest { this.orderId = orderId })
    }

    fun rejected(): Map<String, Double> =
        meterRegistry.find("order.command.rejected").tag("command", "close").counters()
            .associate { it.id.getTag("reason")!! to it.count() }

    override fun close() {
        channel.shutdownNow()
        context.close()
    }

    private fun registerGrpcBeans(context: GenericApplicationContext) {
        context.registerBean(OpenTelemetry::class.java, Supplier { OpenTelemetry.noop() })
        context.registerBean(MeterRegistry::class.java, Supplier { meterRegistry })
        context.registerBean(InternalOrderCloseService::class.java, Supplier { internalOrderCloseService })
        context.registerBean(InternalOrderQueryService::class.java, Supplier { mock<InternalOrderQueryService>() })
        context.registerBean(OrderRepository::class.java, Supplier { mock<OrderRepository>() })
        context.registerBean(OrderItemRepository::class.java, Supplier { mock<OrderItemRepository>() })
        context.registerBean(ShippingRepository::class.java, Supplier { mock<ShippingRepository>() })
        context.registerBean(CartItemRepository::class.java, Supplier { mock<CartItemRepository>() })
        context.registerBean(ReservationFence::class.java, Supplier { mock<ReservationFence>() })
        val scanned = OrderServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
        ClassPathBeanDefinitionScanner(context).apply {
            setMetadataReaderFactory(METADATA_READERS)
            addExcludeFilter { reader, _ -> !GRPC_SERVER_CLASS.matches(reader.classMetadata.className) }
        }.scan(*scanned)
    }

    @ImportAutoConfiguration(
        PropertyPlaceholderAutoConfiguration::class,
        GrpcServerAutoConfiguration::class,
        GrpcServerFactoryAutoConfiguration::class
    )
    class TestConfig

    private companion object {
        const val TOKEN = "test-internal-token"
        val METADATA_READERS = CachingMetadataReaderFactory(DefaultResourceLoader())
        val GRPC_SERVER_CLASS = Regex(""".+\.grpc\.(?!\w*(Adapter|RetryConfig)$)\w+""")
    }
}
