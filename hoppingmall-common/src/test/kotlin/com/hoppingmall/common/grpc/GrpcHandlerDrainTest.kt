package com.hoppingmall.common.grpc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.grpc.MethodDescriptor
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.support.StaticApplicationContext
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

@DisplayName("종료할 때 도는 gRPC 처리 코드 기다리기")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcHandlerDrainTest {

    private val logger = LoggerFactory.getLogger(GrpcHandlerDrain::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()
    private val pools = GrpcHandlerPools(listOf(GrpcHandlerPool("cancel", 1, CANCEL)))
    private val context = StaticApplicationContext()

    @BeforeEach
    fun setUp() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun tearDown() {
        logger.detachAppender(appender)
        pools.shutdown()
    }

    @Test
    fun 도는_호출이_없으면_기다리지_않고_로그도_없다() {
        val drain = drain(Duration.ofSeconds(10))

        assertThat(millisOf { drain.stop() }).isLessThan(1_000)

        assertThat(appender.list).isEmpty()
        assertThat(drain.isRunning).isFalse()
    }

    @Test
    fun 시간이_지나면_풀_이름과_남은_수를_남기고_인터럽트하지_않는다() {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val interrupted = AtomicBoolean()
        val finished = CountDownLatch(1)
        val pool = pools.executors.getValue("cancel")
        repeat(3) { pools.handlerCall(CANCEL.fullMethodName).start() }
        pool.execute {
            entered.countDown()
            try {
                release.await()
            } catch (e: InterruptedException) {
                interrupted.set(true)
            }
            finished.countDown()
        }
        entered.await()
        repeat(2) { pool.execute { } }

        assertThat(millisOf { drain(Duration.ofMillis(300)).stop() }).isBetween(280, 5_000)

        val event = appender.list.single()
        assertThat(event.level).isEqualTo(Level.WARN)
        assertThat(event.formattedMessage)
            .isEqualTo("GrpcHandlersStillRunning: pool=cancel, running=1, waiting=2, gracePeriod=PT0.3S")
        release.countDown()
        finished.await()
        assertThat(interrupted.get()).isFalse()
    }

    @Test
    fun 기다리는_시간은_컨텍스트를_닫기_시작한_때부터_센다() {
        pools.handlerCall(CANCEL.fullMethodName).start()
        val drain = drain(Duration.ofSeconds(3))
        drain.onApplicationEvent(ContextClosedEvent(context))
        Thread.sleep(2_000)

        assertThat(millisOf { drain.stop() }).isBetween(500, 2_000)
    }

    @Test
    fun 다른_컨텍스트가_닫힌_때는_세지_않는다() {
        pools.handlerCall(CANCEL.fullMethodName).start()
        val drain = drain(Duration.ofMillis(500))
        drain.onApplicationEvent(ContextClosedEvent(StaticApplicationContext()))
        Thread.sleep(600)

        assertThat(millisOf { drain.stop() }).isBetween(480, 5_000)
    }

    private fun drain(gracePeriod: Duration) = GrpcHandlerDrain(pools, gracePeriod, context).apply { start() }

    private fun millisOf(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return (System.nanoTime() - start) / 1_000_000
    }

    private companion object {
        val CANCEL: MethodDescriptor<InputStream, InputStream> = object : MethodDescriptor.Marshaller<InputStream> {
            override fun stream(value: InputStream): InputStream = value
            override fun parse(stream: InputStream): InputStream = stream
        }.let { marshaller ->
            MethodDescriptor.newBuilder(marshaller, marshaller)
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(MethodDescriptor.generateFullMethodName("test.PoolService", "Cancel"))
                .build()
        }
    }
}
