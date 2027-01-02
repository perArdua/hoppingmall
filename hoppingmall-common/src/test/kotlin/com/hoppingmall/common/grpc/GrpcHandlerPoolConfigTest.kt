package com.hoppingmall.common.grpc

import io.grpc.BindableService
import io.grpc.CallOptions
import io.grpc.ManagedChannel
import io.grpc.MethodDescriptor
import io.grpc.ServerServiceDefinition
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.kotlin.ServerCalls
import io.grpc.stub.ClientCalls
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration
import net.devh.boot.grpc.server.interceptor.GlobalServerInterceptorRegistry
import net.devh.boot.grpc.server.serverfactory.GrpcServerLifecycle
import net.devh.boot.grpc.server.service.GrpcService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.kafka.listener.AbstractMessageListenerContainer
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

@DisplayName("gRPC 처리 풀의 등록")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcHandlerPoolConfigTest {

    private val scanRunner = ApplicationContextRunner().withUserConfiguration(CommonGrpcScanConfig::class.java)

    private val serverRunner = scanRunner
        .withUserConfiguration(PooledServiceConfig::class.java)
        .withConfiguration(
            AutoConfigurations.of(GrpcServerAutoConfiguration::class.java, GrpcServerFactoryAutoConfiguration::class.java)
        )
        .withPropertyValues("grpc.server.port=-1", "grpc.server.in-process-name=$SERVER_NAME")

    @ParameterizedTest
    @ValueSource(strings = ["net.devh.boot.grpc.server", "net.devh,io.grpc"])
    fun gRPC_서버_라이브러리가_없는_서비스는_그대로_뜨고_풀이_없다(missingPackages: String) {
        scanRunner.withClassLoader(FilteredClassLoader(*missingPackages.split(",").toTypedArray())).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean("grpcHandlerPools")
            assertThat(context).doesNotHaveBean("grpcHandlerPoolServerInterceptor")
            assertThat(context).doesNotHaveBean("grpcHandlerDrain")
            assertThat(context).doesNotHaveBean("grpcHandlerPoolMetricsInitializer")
        }
    }

    @Test
    fun micrometer가_없는_서비스에도_풀은_있다() {
        scanRunner.withClassLoader(FilteredClassLoader("io.micrometer.core")).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasSingleBean(GrpcHandlerPools::class.java)
            assertThat(context).doesNotHaveBean("grpcHandlerPoolMetricsInitializer")
        }
    }

    @Test
    fun 서비스가_선언한_메서드는_그_풀에서_돌고_예외_대응보다_안쪽이다() {
        serverRunner.run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context.getBean(GlobalServerInterceptorRegistry::class.java).serverInterceptors.map { it.javaClass.simpleName })
                .containsSubsequence("GrpcServerExceptionMappingInterceptor", "GrpcHandlerPoolServerInterceptor")

            assertThat(call(COMMAND)).startsWith("grpc-handler-command-")
            assertThat(call(QUERY)).startsWith("grpc-handler-default-")
        }
    }

    @Test
    fun 도는_처리_코드는_gRPC_서버_바로_다음에_Kafka_리스너와_웹_서버보다_먼저_기다린다() {
        serverRunner.run { context ->
            assertThat(context.getBean(GrpcHandlerDrain::class.java).phase)
                .isEqualTo(context.getBean(GrpcServerLifecycle::class.java).phase - 1)
                .isGreaterThan(AbstractMessageListenerContainer.DEFAULT_PHASE)
                .isGreaterThan(WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE)
        }
    }

    @Test
    fun 풀_크기는_설정으로_바꾸고_도는_수와_기다리는_수와_한도를_지표로_보인다() {
        val registry = SimpleMeterRegistry()
        val histograms = ConcurrentHashMap<String, DistributionStatisticConfig>()
        registry.config().meterFilter(object : MeterFilter {
            override fun configure(id: Meter.Id, config: DistributionStatisticConfig): DistributionStatisticConfig =
                config.also { histograms[id.name] = it }
        })
        serverRunner
            .withBean(SimpleMeterRegistry::class.java, { registry })
            .withPropertyValues("grpc.handler-pool.default.size=3", "grpc.handler-pool.command.size=1")
            .run { context ->
                val service = context.getBean(PooledService::class.java)
                val channel = channel()
                try {
                    val calls = (1..3).map { ClientCalls.futureUnaryCall(channel.newCall(COMMAND, CallOptions.DEFAULT), "막힘") }
                    val pool = context.getBean(GrpcHandlerPools::class.java).executors.getValue("command")
                    await { pool.queue.size == 2 }
                    assertThat(service.entered.await(10, TimeUnit.SECONDS)).isTrue()

                    assertThat(gauge(registry, "executor.active", "grpc-handler-command")).isEqualTo(1.0)
                    assertThat(gauge(registry, "executor.queued", "grpc-handler-command")).isEqualTo(2.0)
                    assertThat(gauge(registry, "executor.pool.max", "grpc-handler-command")).isEqualTo(1.0)
                    assertThat(gauge(registry, "executor.active", "grpc-handler-default")).isEqualTo(0.0)
                    assertThat(gauge(registry, "executor.pool.max", "grpc-handler-default")).isEqualTo(3.0)
                    assertThat(queueTimer(registry, "grpc-handler-command").count()).isEqualTo(1)

                    Thread.sleep(300)
                    service.release.countDown()
                    calls.forEach { it.get(10, TimeUnit.SECONDS) }

                    val queueTimer = queueTimer(registry, "grpc-handler-command")
                    assertThat(queueTimer.count()).isEqualTo(3)
                    assertThat(queueTimer.totalTime(TimeUnit.MILLISECONDS)).isBetween(600.0, 60_000.0)
                    assertThat(queueTimer(registry, "grpc-handler-default").count()).isZero()
                    call(QUERY)
                    assertThat(queueTimer(registry, "grpc-handler-default").count()).isEqualTo(1)
                    assertThat(queueTimer.count()).isEqualTo(3)
                    assertThat(registry.find("executor.idle").timers().flatMap { it.id.tags }.map { it.key }).containsOnly("name")
                    val histogram = histograms.getValue("executor.idle")
                    assertThat(histogram.isPercentileHistogram).isTrue()
                    assertThat(histogram.minimumExpectedValueAsDouble).isEqualTo(TimeUnit.MILLISECONDS.toNanos(1).toDouble())
                    assertThat(histogram.maximumExpectedValueAsDouble).isEqualTo(TimeUnit.SECONDS.toNanos(10).toDouble())
                } finally {
                    channel.shutdownNow()
                }
            }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 운영_프로필에서도_부른_적이_없는_풀의_지표까지_있다(profile: String) {
        val registry = SimpleMeterRegistry()
        serverRunner
            .withBean(SimpleMeterRegistry::class.java, { registry })
            .withPropertyValues("spring.profiles.active=$profile")
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(listOf("default", "command").map { queueTimer(registry, "grpc-handler-$it").count() }).containsOnly(0)
            }
    }

    @Test
    fun 설정한_크기가_잘못되면_뜨지_않는다() {
        serverRunner.withPropertyValues("grpc.handler-pool.command.size=0").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("gRPC handler pool sizes must be positive: {command=0}")
        }
    }

    @Test
    fun 컨텍스트를_닫으면_도는_호출과_기다리는_호출이_끝난_뒤에_풀이_닫힌다() {
        serverRunner.withPropertyValues("grpc.handler-pool.command.size=1").run { context ->
            val service = context.getBean(PooledService::class.java)
            val pool = context.getBean(GrpcHandlerPools::class.java).executors.getValue("command")
            val channel = channel()
            try {
                val running = ClientCalls.futureUnaryCall(channel.newCall(COMMAND, CallOptions.DEFAULT), "막힘")
                assertThat(service.entered.await(10, TimeUnit.SECONDS)).isTrue()
                val waiting = ClientCalls.futureUnaryCall(channel.newCall(COMMAND, CallOptions.DEFAULT), "막힘")
                await { pool.queue.size == 1 }

                val closed = CompletableFuture.runAsync { (context.sourceApplicationContext as ConfigurableApplicationContext).close() }
                val lifecycle = context.getBean(GrpcServerLifecycle::class.java)
                await { !lifecycle.isRunning }
                Thread.sleep(200)
                assertThat(closed.isDone).isFalse()
                assertThat(pool.isShutdown).isFalse()
                service.release.countDown()

                assertThat(running.get(10, TimeUnit.SECONDS)).startsWith("grpc-handler-command-")
                assertThat(waiting.get(10, TimeUnit.SECONDS)).startsWith("grpc-handler-command-")
                closed.get(10, TimeUnit.SECONDS)
                assertThat(pool.isShutdown).isTrue()
            } finally {
                service.release.countDown()
                channel.shutdownNow()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["막힘", "IO에서 막힘"])
    fun 부른_쪽이_떠난_뒤에도_도는_처리_코드가_끝나야_데이터_소스가_닫힌다(request: String) {
        serverRunner.withPropertyValues("grpc.handler-pool.command.size=1").run { context ->
            val service = context.getBean(PooledService::class.java)
            val dataSource = context.getBean(StandInDataSource::class.java)
            val pool = context.getBean(GrpcHandlerPools::class.java).executors.getValue("command")
            val channel = channel()
            try {
                val expired = CallOptions.DEFAULT.withDeadlineAfter(300, TimeUnit.MILLISECONDS)
                val calls = (1..3).map { ClientCalls.futureUnaryCall(channel.newCall(COMMAND, expired), request) }
                assertThat(service.entered.await(10, TimeUnit.SECONDS)).isTrue()
                calls.forEach { call ->
                    assertThatThrownBy { call.get(10, TimeUnit.SECONDS) }.hasMessageContaining("DEADLINE_EXCEEDED")
                }

                val closed = CompletableFuture.runAsync { (context.sourceApplicationContext as ConfigurableApplicationContext).close() }
                val server = context.getBean(GrpcServerLifecycle::class.java)
                await { !server.isRunning }
                Thread.sleep(300)
                assertThat(closed.isDone).isFalse()
                assertThat(dataSource.closed).isFalse()
                service.release.countDown()

                closed.get(10, TimeUnit.SECONDS)
                assertThat(service.dataSourceClosedAtFinish).containsOnly(false)
                assertThat(dataSource.closed).isTrue()
                assertThat(pool.isShutdown).isTrue()
            } finally {
                service.release.countDown()
                channel.shutdownNow()
            }
        }
    }

    @Test
    fun 종료_대기_시간이_지나도_도는_명령을_인터럽트하지_않는다() {
        serverRunner.withPropertyValues("grpc.server.shutdown-grace-period=100ms").run { context ->
            val service = context.getBean(PooledService::class.java)
            val pool = context.getBean(GrpcHandlerPools::class.java).executors.getValue("command")
            val channel = channel()
            try {
                ClientCalls.futureUnaryCall(channel.newCall(COMMAND, CallOptions.DEFAULT), "막힘")
                assertThat(service.entered.await(10, TimeUnit.SECONDS)).isTrue()

                CompletableFuture.runAsync { (context.sourceApplicationContext as ConfigurableApplicationContext).close() }
                    .get(10, TimeUnit.SECONDS)

                assertThat(pool.isShutdown).isTrue()
                assertThat(service.finished.count).isEqualTo(1)
                service.release.countDown()
                assertThat(service.finished.await(10, TimeUnit.SECONDS)).isTrue()
            } finally {
                service.release.countDown()
                channel.shutdownNow()
            }
        }
    }

    private fun call(method: MethodDescriptor<String, String>): String {
        val channel = channel()
        try {
            return ClientCalls.blockingUnaryCall(channel, method, CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS), "이름")
        } finally {
            channel.shutdownNow()
        }
    }

    private fun channel(): ManagedChannel = InProcessChannelBuilder.forName(SERVER_NAME)
        .intercept(InternalTokenClientInterceptor(COMMON_SCAN_TOKEN))
        .build()

    private fun queueTimer(registry: SimpleMeterRegistry, pool: String): Timer =
        registry.get("executor.idle").tag("name", pool).timer()

    private fun gauge(registry: SimpleMeterRegistry, name: String, pool: String): Double =
        registry.get(name).tag("name", pool).gauge().value()

    private fun await(condition: () -> Boolean) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < limit) Thread.sleep(5)
        assertThat(condition()).isTrue()
    }

    class PooledServiceConfig {

        @Bean
        fun standInDataSource(): StandInDataSource = StandInDataSource()

        @Bean
        @GrpcService
        fun pooledService(dataSource: StandInDataSource): PooledService = PooledService(dataSource)

        @Bean
        fun commandPool(): GrpcHandlerPool = GrpcHandlerPool("command", 2, COMMAND)
    }

    class StandInDataSource : AutoCloseable {
        @Volatile
        var closed = false

        override fun close() {
            closed = true
        }
    }

    class PooledService(private val dataSource: StandInDataSource) : BindableService {
        val dataSourceClosedAtFinish = ConcurrentLinkedQueue<Boolean>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)

        override fun bindService(): ServerServiceDefinition = ServerServiceDefinition.builder(SERVICE)
            .addMethod(ServerCalls.unaryServerMethodDefinition(EmptyCoroutineContext, COMMAND) { handle(it) })
            .addMethod(ServerCalls.unaryServerMethodDefinition(EmptyCoroutineContext, QUERY) { handle(it) })
            .build()

        private suspend fun handle(request: String): String {
            if (request == "막힘") block()
            if (request == "IO에서 막힘") withContext(Dispatchers.IO) { block() }
            return Thread.currentThread().name
        }

        private fun block() {
            entered.countDown()
            release.await(60, TimeUnit.SECONDS)
            dataSourceClosedAtFinish.add(dataSource.closed)
            finished.countDown()
        }
    }

    private object TextMarshaller : MethodDescriptor.Marshaller<String> {
        override fun stream(value: String): InputStream = ByteArrayInputStream(value.toByteArray())
        override fun parse(stream: InputStream): String = stream.readBytes().decodeToString()
    }

    private companion object {
        const val SERVER_NAME = "handler-pool-config-test"
        const val SERVICE = "test.PooledService"
        val COMMAND = method("Command")
        val QUERY = method("Query")

        fun method(name: String): MethodDescriptor<String, String> =
            MethodDescriptor.newBuilder(TextMarshaller, TextMarshaller)
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, name))
                .build()
    }
}
