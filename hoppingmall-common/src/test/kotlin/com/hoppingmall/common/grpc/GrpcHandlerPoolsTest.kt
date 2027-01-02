package com.hoppingmall.common.grpc

import io.grpc.MethodDescriptor
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.InputStream
import java.util.concurrent.TimeUnit

@DisplayName("gRPC 처리 풀의 선언과 크기")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcHandlerPoolsTest {

    @ParameterizedTest
    @CsvSource("1, 16", "2, 16", "15, 16", "16, 16", "17, 17", "64, 64")
    fun 기본_풀은_열여섯과_프로세서_수_가운데_큰_쪽이다(processors: Int, expected: Int) {
        assertThat(GrpcHandlerPools.defaultPoolSize(processors)).isEqualTo(expected)
    }

    @Test
    fun 선언이_없으면_기본_풀만_있고_설정이_없으면_선언한_크기를_쓴다() {
        assertThat(sizesOf(GrpcHandlerPools(emptyList()))).isEqualTo(mapOf("default" to GrpcHandlerPools.defaultPoolSize()))
        assertThat(sizesOf(GrpcHandlerPools(listOf(GrpcHandlerPool("cancel", 7, FIRST)))))
            .isEqualTo(mapOf("default" to GrpcHandlerPools.defaultPoolSize(), "cancel" to 7))
    }

    @Test
    fun 설정한_크기가_선언한_크기를_이긴다() {
        val pools = GrpcHandlerPools(listOf(GrpcHandlerPool("cancel", 7, FIRST), GrpcHandlerPool("reserve", 9, SECOND))) { name, size ->
            if (name == "reserve") size else 1
        }

        assertThat(sizesOf(pools)).isEqualTo(mapOf("default" to 1, "cancel" to 1, "reserve" to 9))
    }

    @Test
    fun 스레드는_필요할_때_만들고_놀면_없앤다() {
        val pool = GrpcHandlerPools(emptyList()).executors.getValue("default")

        assertThat(pool.poolSize).isZero()
        assertThat(pool.allowsCoreThreadTimeOut()).isTrue()
        assertThat(pool.getKeepAliveTime(TimeUnit.SECONDS)).isEqualTo(60)
        assertThat(pool.submit<Boolean> { Thread.currentThread().isDaemon }.get(10, TimeUnit.SECONDS)).isTrue()
        pool.shutdown()
    }

    @Test
    fun 대기열에는_한도가_없어_스레드를_기다리는_호출을_거절하지_않는다() {
        val pools = GrpcHandlerPools(listOf(GrpcHandlerPool("cancel", 1, FIRST)))

        assertThat(pools.executors.values.map { it.queue.remainingCapacity() }).containsExactly(Int.MAX_VALUE, Int.MAX_VALUE)
    }

    @Test
    fun 호출은_맡긴_때부터_끝난_때까지_한_번만_센다() {
        val pools = GrpcHandlerPools(listOf(GrpcHandlerPool("cancel", 1, FIRST)))
        val call = pools.handlerCall(FIRST.fullMethodName)
        assertThat(pools.openCalls()).isEmpty()

        repeat(2) { call.start() }
        pools.handlerCall(SECOND.fullMethodName).start()
        assertThat(pools.openCalls()).isEqualTo(mapOf("cancel" to 1, "default" to 1))

        repeat(2) { call.finish() }
        call.start()
        assertThat(pools.openCalls()).isEqualTo(mapOf("default" to 1))
    }

    @Test
    fun 두_번_끝나거나_맡기기_전에_끝난_호출이_도는_다른_호출을_가리지_않는다() {
        val pools = GrpcHandlerPools(listOf(GrpcHandlerPool("cancel", 1, FIRST)))
        pools.handlerCall(FIRST.fullMethodName).start()

        pools.handlerCall(FIRST.fullMethodName).run {
            start()
            repeat(2) { finish() }
        }
        assertThat(pools.openCalls()).isEqualTo(mapOf("cancel" to 1))

        pools.handlerCall(FIRST.fullMethodName).run {
            finish()
            start()
        }
        assertThat(pools.openCalls()).isEqualTo(mapOf("cancel" to 1))
    }

    @Test
    fun 같은_이름이나_같은_메서드를_두_번_선언하면_뜨지_않는다() {
        assertThatIllegalArgumentException()
            .isThrownBy { GrpcHandlerPools(listOf(GrpcHandlerPool("cancel", 1, FIRST), GrpcHandlerPool("cancel", 1, SECOND))) }
            .withMessageContaining("cancel")
        assertThatIllegalArgumentException()
            .isThrownBy { GrpcHandlerPools(listOf(GrpcHandlerPool("cancel", 1, FIRST), GrpcHandlerPool("reserve", 1, SECOND, FIRST))) }
            .withMessageContaining(FIRST.fullMethodName)
    }

    @ParameterizedTest
    @ValueSource(ints = [0, -1])
    fun 크기가_1보다_작으면_뜨지_않는다(size: Int) {
        assertThatIllegalArgumentException()
            .isThrownBy { GrpcHandlerPools(listOf(GrpcHandlerPool("cancel", size, FIRST))) }
            .withMessageContaining("cancel")
        assertThatIllegalArgumentException()
            .isThrownBy { GrpcHandlerPools(emptyList()) { _, _ -> size } }
            .withMessageContaining("default")
    }

    @ParameterizedTest
    @ValueSource(strings = ["default", "", "Cancel", "cancel pool", "cancel-", "cancel.pool"])
    fun 쓸_수_없는_이름은_선언할_수_없다(name: String) {
        assertThatIllegalArgumentException().isThrownBy { GrpcHandlerPool(name, 1, FIRST) }
    }

    @Test
    fun 메서드가_없는_풀은_선언할_수_없다() {
        assertThatIllegalArgumentException().isThrownBy { GrpcHandlerPool("cancel", 1) }
    }

    private fun sizesOf(pools: GrpcHandlerPools): Map<String, Int> = pools.executors.mapValues { it.value.maximumPoolSize }

    private companion object {
        val FIRST = method("First")
        val SECOND = method("Second")

        fun method(name: String): MethodDescriptor<InputStream, InputStream> {
            val marshaller = object : MethodDescriptor.Marshaller<InputStream> {
                override fun stream(value: InputStream): InputStream = value
                override fun parse(stream: InputStream): InputStream = stream
            }
            return MethodDescriptor.newBuilder(marshaller, marshaller)
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(MethodDescriptor.generateFullMethodName("test.PoolService", name))
                .build()
        }
    }
}
