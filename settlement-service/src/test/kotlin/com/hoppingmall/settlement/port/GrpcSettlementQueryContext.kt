package com.hoppingmall.settlement.port

import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.order.grpc.SellerPeriodRequest
import com.hoppingmall.settlement.SettlementServiceApplication
import com.hoppingmall.settlement.grpc.GrpcOrderItemQueryAdapter
import com.hoppingmall.settlement.grpc.GrpcRefundQueryAdapter
import com.hoppingmall.settlement.grpc.GrpcSellerQueryAdapter
import com.hoppingmall.user.grpc.SellerQueryServiceGrpc
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.Channel
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.trace.SdkTracerProvider
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import net.devh.boot.grpc.client.autoconfigure.GrpcClientHealthAutoConfiguration
import net.devh.boot.grpc.client.channelfactory.GrpcChannelFactory
import org.assertj.core.api.Assertions.assertThat
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import org.springframework.context.support.GenericApplicationContext
import java.net.InetAddress
import java.net.ServerSocket
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.function.Supplier

class GrpcSettlementQueryContext(vararg profiles: String) : AutoCloseable {

    val callee = GrpcQueryCallee(
        listOf(
            OrderQueryServiceGrpc.getFindDeliveredItemsBySellerAndPeriodMethod(),
            OrderQueryServiceGrpc.getFindCompletedRefundsBySellerAndPeriodMethod(),
            SellerQueryServiceGrpc.getFindSellerByUserIdMethod()
        )
    )

    private val silentSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    val beans: ConfigurableApplicationContext = SpringApplicationBuilder(TestConfig::class.java)
        .web(WebApplicationType.NONE)
        .profiles(*profiles)
        .initializers(ApplicationContextInitializer<GenericApplicationContext>(::registerGrpcBeans))
        .run(
            "--grpc.client.order-service.address=${callee.address}",
            "--grpc.client.user-service.address=${callee.address}",
            "--grpc.client.$REFUSED.address=${GrpcQueryCallee.REFUSED_ADDRESS}",
            "--grpc.client.$REFUSED.negotiation-type=plaintext",
            "--grpc.client.$SILENT.address=static://127.0.0.1:${silentSocket.localPort}",
            "--grpc.client.$SILENT.negotiation-type=plaintext"
        )

    val circuitBreakerRegistry: CircuitBreakerRegistry = beans.getBean(CircuitBreakerRegistry::class.java)

    fun orderItems(): OrderItemQueryPort = beans.getBean(adapterName("OrderItemQueryAdapter"), OrderItemQueryPort::class.java)

    fun refunds(): RefundQueryPort = beans.getBean(adapterName("RefundQueryAdapter"), RefundQueryPort::class.java)

    fun sellers(): SellerQueryPort = beans.getBean(adapterName("SellerQueryAdapter"), SellerQueryPort::class.java)

    fun sellersBehindSilentAddress(): SellerQueryPort =
        beans.getBean("${SILENT}SellerQueryAdapter", SellerQueryPort::class.java)

    fun channel(name: String): Channel = beans.getBean(GrpcChannelFactory::class.java).createChannel(name)

    fun periodQuestionsAsked(rpc: String): List<PeriodQuestion> = callee.calls.map {
        assertThat(it.rpc).isEqualTo(rpc)
        val request = SellerPeriodRequest.parseFrom(it.message)
        PeriodQuestion(request.sellerUserId, localDateTime(request.periodStart), localDateTime(request.periodEnd))
    }

    override fun close() {
        beans.close()
        silentSocket.close()
        callee.close()
    }

    private fun adapterName(suffix: String): String = if (callee.reachable) "grpc$suffix" else "$REFUSED$suffix"

    private fun localDateTime(value: String): LocalDateTime = LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME)

    private fun registerGrpcBeans(context: GenericApplicationContext) {
        context.registerBean(OpenTelemetry::class.java, Supplier { tracingOpenTelemetry() })
        val scanned = SettlementServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
        ClassPathBeanDefinitionScanner(context).apply {
            addExcludeFilter { reader, _ -> !GRPC_CLASS.matches(reader.classMetadata.className) }
        }.scan(*scanned)
        listOf(REFUSED, SILENT).forEach { name -> registerAdaptersOver(name, context) }
    }

    private fun registerAdaptersOver(channelName: String, context: GenericApplicationContext) {
        val channel by lazy { context.getBean(GrpcChannelFactory::class.java).createChannel(channelName) }
        context.registerBean("${channelName}OrderItemQueryAdapter", GrpcOrderItemQueryAdapter::class.java, Supplier {
            GrpcOrderItemQueryAdapter(OrderQueryServiceGrpc.newBlockingStub(channel))
        })
        context.registerBean("${channelName}RefundQueryAdapter", GrpcRefundQueryAdapter::class.java, Supplier {
            GrpcRefundQueryAdapter(OrderQueryServiceGrpc.newBlockingStub(channel))
        })
        context.registerBean("${channelName}SellerQueryAdapter", GrpcSellerQueryAdapter::class.java, Supplier {
            GrpcSellerQueryAdapter(SellerQueryServiceGrpc.newBlockingStub(channel))
        })
    }

    private fun tracingOpenTelemetry(): OpenTelemetry = OpenTelemetrySdk.builder()
        .setTracerProvider(SdkTracerProvider.builder().build())
        .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
        .build()

    @ImportAutoConfiguration(
        PropertyPlaceholderAutoConfiguration::class,
        AopAutoConfiguration::class,
        CircuitBreakerAutoConfiguration::class,
        RetryAutoConfiguration::class,
        GrpcClientAutoConfiguration::class,
        GrpcClientHealthAutoConfiguration::class
    )
    class TestConfig

    companion object {
        private const val REFUSED = "refused"
        private const val SILENT = "silent"
        private val GRPC_CLASS = Regex(""".+\.grpc\.\w+""")
    }
}
