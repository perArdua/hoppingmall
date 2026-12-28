package com.hoppingmall.common.shutdown

import com.hoppingmall.common.config.SchedulingConfig
import com.hoppingmall.common.grpc.GrpcHandlerPoolConfig
import io.grpc.BindableService
import io.grpc.CallOptions
import io.grpc.ManagedChannel
import io.grpc.MethodDescriptor
import io.grpc.ServerServiceDefinition
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.kotlin.ServerCalls
import io.grpc.stub.ClientCalls
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.SpanProcessor
import jakarta.servlet.http.HttpServlet
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration
import net.devh.boot.grpc.server.service.GrpcService
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.consumer.OffsetCommitCallback
import org.apache.kafka.clients.consumer.OffsetResetStrategy
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.context.LifecycleAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.servlet.ServletRegistrationBean
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.kafka.annotation.EnableKafka
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory
import org.springframework.kafka.config.KafkaListenerEndpointRegistry
import org.springframework.kafka.core.ConsumerFactory
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

@DisplayName("도는 일을 둔 채 서비스를 닫을 때")
@DisplayNameGeneration(ReplaceUnderscores::class)
class ShutdownBudgetCloseTest {

    @Test
    fun 끝나지_않는_일이_모든_곳에_있어도_정한_시간의_합_안에_닫힌다() {
        withBusyService { context, work, _, _ ->
            val started = System.nanoTime()
            val closed = CompletableFuture.runAsync { context.close() }

            closed.get(CLOSE_LIMIT.toMillis() + 60_000, TimeUnit.MILLISECONDS)

            val waited = Duration.ofNanos(System.nanoTime() - started)
            assertThat(work.finished).isEmpty()
            assertThat(waited).isGreaterThan(BUSY_PHASES).isLessThan(CLOSE_LIMIT + SLOW_MACHINE)
        }
    }

    @Test
    fun 합에는_실제로_차례로_기다리는_단계가_모두_들어_있다() {
        assertThat(CLOSE_LIMIT).isEqualTo(BUSY_PHASES + ShutdownBudget.OTHER_PHASE)
    }

    @Test
    fun 리스너는_한_번에_가져온_묶음이_아니라_도는_메시지까지만_끝내고_멈춘다() {
        withBusyService { context, work, _, _ ->
            val stopped = CountDownLatch(1)
            context.getBean(KafkaListenerEndpointRegistry::class.java).stop { stopped.countDown() }
            assertThat(stopped.await(200, TimeUnit.MILLISECONDS)).isFalse()

            work.release.countDown()

            assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue()
            assertThat(context.getBean(WorkListener::class.java).handled).containsExactly("일 0")
            assertThat(context.getBean(WorkConsumer::class.java).committed.last().offset()).isEqualTo(1L)
        }
    }

    @Test
    fun 추적을_받는_곳이_답하지_않으면_라이브러리에_고정된_시간만큼_기다린다() {
        val neverFlushed = mock<SpanProcessor> { on { shutdown() } doReturn CompletableResultCode() }
        val tracerProvider = SdkTracerProvider.builder().addSpanProcessor(neverFlushed).build()

        val started = System.nanoTime()
        tracerProvider.close()

        assertThat(Duration.ofNanos(System.nanoTime() - started))
            .isBetween(ShutdownBudget.TRACE_FLUSH - Duration.ofMillis(100), ShutdownBudget.TRACE_FLUSH + Duration.ofMillis(900))
    }

    @Test
    fun 시간_안에_끝나는_일은_모두_답을_내고_그_뒤에_데이터_소스가_닫힌다() {
        withBusyService { context, work, http, grpc ->
            val closed = CompletableFuture.runAsync { context.close() }
            Thread.sleep(1_000)
            assertThat(closed.isDone).isFalse()

            work.release.countDown()

            assertThat(http.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200)
            assertThat(grpc.get(10, TimeUnit.SECONDS)).isEqualTo("끝")
            closed.get(10, TimeUnit.SECONDS)
            assertThat(work.finished).isEqualTo(PLACES.associateWith { "데이터 소스 열림" })
            assertThat(work.dataSource.closed).isTrue()
        }
    }

    private fun withBusyService(
        test: (ConfigurableApplicationContext, Work, Future<HttpResponse<String>>, Future<String>) -> Unit
    ) {
        val context = SpringApplicationBuilder(BusyService::class.java).web(WebApplicationType.SERVLET)
            .run("--server.port=0", "--grpc.server.port=-1", "--grpc.server.in-process-name=$SERVER_NAME", "--spring.main.banner-mode=off")
        val work = context.getBean(Work::class.java)
        val channel: ManagedChannel = InProcessChannelBuilder.forName(SERVER_NAME).build()
        try {
            val port = (context as ServletWebServerApplicationContext).webServer.port
            val http = HttpClient.newHttpClient().sendAsync(
                HttpRequest.newBuilder(URI("http://localhost:$port/work")).build(), HttpResponse.BodyHandlers.ofString()
            )
            val grpc = ClientCalls.futureUnaryCall(channel.newCall(COMMAND, CallOptions.DEFAULT), "일")
            assertThat(work.entered.await(20, TimeUnit.SECONDS)).describedAs("시작한 곳 ${work.places}").isTrue()

            test(context, work, http, grpc)
        } finally {
            work.release.countDown()
            channel.shutdownNow()
            context.close()
        }
    }

    @EnableKafka
    @EnableScheduling
    @Import(
        ShutdownBudgetConfig::class,
        GrpcServerShutdownBudgetConfig::class,
        KafkaShutdownBudgetConfig::class,
        GrpcHandlerPoolConfig::class,
        SchedulingConfig::class
    )
    @ImportAutoConfiguration(
        LifecycleAutoConfiguration::class,
        ServletWebServerFactoryAutoConfiguration::class,
        GrpcServerAutoConfiguration::class,
        GrpcServerFactoryAutoConfiguration::class
    )
    class BusyService {

        @Bean
        fun standInDataSource(): StandInDataSource = StandInDataSource()

        @Bean
        fun work(dataSource: StandInDataSource): Work = Work(dataSource)

        @Bean
        fun workServlet(work: Work): ServletRegistrationBean<HttpServlet> = ServletRegistrationBean(
            object : HttpServlet() {
                override fun doGet(request: HttpServletRequest, response: HttpServletResponse) = work.run("HTTP")
            },
            "/work"
        )

        @Bean
        @GrpcService
        fun workGrpcService(work: Work): BindableService = object : BindableService {
            override fun bindService(): ServerServiceDefinition = ServerServiceDefinition.builder(SERVICE)
                .addMethod(ServerCalls.unaryServerMethodDefinition(EmptyCoroutineContext, COMMAND) {
                    work.run("gRPC")
                    "끝"
                })
                .build()
        }

        @Bean
        fun kafkaListenerContainerFactory(workConsumer: WorkConsumer): ConcurrentKafkaListenerContainerFactory<String, String> =
            ConcurrentKafkaListenerContainerFactory<String, String>().also { it.consumerFactory = consumerFactory(workConsumer) }

        @Bean(destroyMethod = "")
        fun workConsumer(): WorkConsumer = WorkConsumer()

        @Bean
        fun workListener(work: Work): WorkListener = WorkListener(work)

        @Bean
        fun workBatch(work: Work): WorkBatch = WorkBatch(work)

        private fun consumerFactory(consumer: WorkConsumer): ConsumerFactory<String, String> = mock {
            on { createConsumer(anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull()) } doReturn consumer
            on { createConsumer(anyOrNull(), anyOrNull(), anyOrNull()) } doReturn consumer
            on { configurationProperties } doReturn emptyMap()
        }
    }

    class WorkConsumer : MockConsumer<String, String>(OffsetResetStrategy.EARLIEST) {
        val committed = ConcurrentLinkedQueue<OffsetAndMetadata>()

        init {
            val partition = TopicPartition(TOPIC, 0)
            updateBeginningOffsets(mapOf(partition to 0L))
            schedulePollTask {
                rebalance(listOf(partition))
                repeat(3) { addRecord(ConsumerRecord(TOPIC, 0, it.toLong(), "키", "일 $it")) }
            }
        }

        override fun commitAsync(offsets: Map<TopicPartition, OffsetAndMetadata>, callback: OffsetCommitCallback?) {
            committed.addAll(offsets.values)
            super.commitAsync(offsets, callback)
        }
    }

    class WorkListener(private val work: Work) {
        val handled = ConcurrentLinkedQueue<String>()

        @KafkaListener(topics = [TOPIC], groupId = "shutdown-budget")
        fun handle(message: String) {
            handled.add(message)
            work.run("Kafka")
        }
    }

    class WorkBatch(private val work: Work) {
        @Scheduled(fixedDelay = 3_600_000)
        fun run() = work.run("스케줄러")
    }

    class StandInDataSource : AutoCloseable {
        @Volatile
        var closed = false

        override fun close() {
            closed = true
        }
    }

    class Work(val dataSource: StandInDataSource) {
        val entered = CountDownLatch(PLACES.size)
        val release = CountDownLatch(1)
        val places: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val finished = ConcurrentHashMap<String, String>()

        fun run(place: String) {
            if (places.add(place)) entered.countDown()
            while (true) {
                try {
                    release.await()
                    break
                } catch (e: InterruptedException) {
                    continue
                }
            }
            finished[place] = if (dataSource.closed) "데이터 소스 닫힘" else "데이터 소스 열림"
        }
    }

    private object TextMarshaller : MethodDescriptor.Marshaller<String> {
        override fun stream(value: String): InputStream = ByteArrayInputStream(value.toByteArray())
        override fun parse(stream: InputStream): String = stream.readBytes().decodeToString()
    }

    private companion object {
        const val SERVER_NAME = "shutdown-budget-close-test"
        const val SERVICE = "test.WorkService"
        const val TOPIC = "work"
        val PLACES = listOf("gRPC", "Kafka", "HTTP", "스케줄러")
        val SLOW_MACHINE: Duration = Duration.ofSeconds(10)
        val BUSY_PHASES: Duration = ShutdownBudget.GRPC_CALLS + ShutdownBudget.KAFKA_LISTENERS +
            ShutdownBudget.WEB_REQUESTS + ShutdownBudget.WEB_SERVER_STOP + ShutdownBudget.BACKGROUND_TASKS
        val CLOSE_LIMIT: Duration = ShutdownBudget.TOTAL - ShutdownBudget.PRE_STOP - ShutdownBudget.BEAN_CLOSE
        val COMMAND: MethodDescriptor<String, String> = MethodDescriptor.newBuilder(TextMarshaller, TextMarshaller)
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "Command"))
            .build()
    }
}
