package com.hoppingmall.payment.grpc

import com.hoppingmall.common.grpc.GrpcHandlerPools
import com.hoppingmall.common.grpc.InternalTokenServerInterceptor
import com.hoppingmall.payment.PaymentServiceApplication
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.service.PaymentCommandService
import com.hoppingmall.payment.payment.service.PaymentStatusReader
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

class PaymentCommandServer(
    private val paymentCommandService: PaymentCommandService,
    vararg properties: String
) : AutoCloseable {

    val meterRegistry = SimpleMeterRegistry()

    private val name = "payment-command-${UUID.randomUUID()}"

    private val context: ConfigurableApplicationContext = SpringApplicationBuilder(TestConfig::class.java)
        .web(WebApplicationType.NONE)
        .initializers(ApplicationContextInitializer<GenericApplicationContext>(::registerGrpcBeans))
        .run(
            "--internal.service.token=$TOKEN",
            "--grpc.server.port=-1",
            "--grpc.server.in-process-name=$name",
            *properties
        )

    private val channel: ManagedChannel = InProcessChannelBuilder.forName(name).build()

    val pools: GrpcHandlerPools = context.getBean(GrpcHandlerPools::class.java)

    val stub: PaymentCommandServiceGrpc.PaymentCommandServiceBlockingStub =
        PaymentCommandServiceGrpc.newBlockingStub(channel).withInterceptors(
            MetadataUtils.newAttachHeadersInterceptor(
                Metadata().apply { put(InternalTokenServerInterceptor.INTERNAL_TOKEN_KEY, TOKEN) }
            )
        )

    fun cancelByOrder(orderId: Long): CancelPaymentByOrderResponse =
        stub.cancelPaymentByOrder(cancelPaymentByOrderRequest { this.orderId = orderId })

    fun rejected(): Map<String, Double> =
        meterRegistry.find("payment.command.rejected").tag("command", "cancel").counters()
            .associate { it.id.getTag("reason")!! to it.count() }

    override fun close() {
        channel.shutdownNow()
        context.close()
    }

    private fun registerGrpcBeans(context: GenericApplicationContext) {
        context.registerBean(OpenTelemetry::class.java, Supplier { OpenTelemetry.noop() })
        context.registerBean(MeterRegistry::class.java, Supplier { meterRegistry })
        context.registerBean(PaymentRepository::class.java, Supplier { mock<PaymentRepository>() })
        context.registerBean(PaymentStatusReader::class.java, Supplier { mock<PaymentStatusReader>() })
        context.registerBean(PaymentCommandService::class.java, Supplier { paymentCommandService })
        val scanned = PaymentServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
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
