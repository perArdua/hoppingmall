package com.hoppingmall.common.grpc

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File

@DisplayName("공통 설정을 거치지 않는 gRPC 서버와 채널")
@DisplayNameGeneration(ReplaceUnderscores::class)
@Tag("every-module")
class GrpcHandBuiltConnectionTest {

    private val modules = checkNotNull(File("..").listFiles()).filter { it.resolve("src/main").isDirectory }

    @Test
    fun 모든_모듈의_main_코드를_읽는다() {
        assertThat(modules.map { it.name }).contains(
            "hoppingmall-common", "order-service", "payment-service", "product-service", "settlement-service", "user-service"
        )
    }

    @Test
    fun 어느_모듈의_main_코드도_gRPC_서버를_직접_만들거나_허용_간격을_따로_정하지_않는다() {
        assertThat(mainFilesWith(HAND_BUILT_SERVER)).containsExactly("GrpcServerKeepAliveConfig.kt")
    }

    @Test
    fun 어느_모듈의_main_코드도_gRPC_채널을_직접_만들거나_keepalive를_따로_정하지_않는다() {
        assertThat(mainFilesWith(HAND_BUILT_CHANNEL)).containsExactly("GrpcClientKeepAliveConfig.kt")
    }

    @Test
    fun 모든_gRPC_서비스는_코루틴_서비스라_처리_풀에서_돌고_기본_디스패처로_옮기지_않는다() {
        val services = mainFiles().filter { it.readText().contains("@GrpcService") }

        assertThat(services).isNotEmpty().allSatisfy { assertThat(it.readText()).contains("CoroutineImplBase()") }
        assertThat(mainFilesWith(NOT_COROUTINE_SERVICE)).isEmpty()
        assertThat(mainFilesWith(OTHER_DISPATCHER)).isEmpty()
    }

    private fun mainFilesWith(pattern: Regex): List<String> = mainFiles()
        .filter { pattern.containsMatchIn(it.readText()) }
        .map { it.name }

    private fun mainFiles(): List<File> = modules
        .flatMap { module -> module.resolve("src/main").walk().filter { it.extension in setOf("kt", "java") } }

    private companion object {
        val NOT_COROUTINE_SERVICE = Regex("""(?<!Coroutine)ImplBase\b|\bBindableService\b|\bbindService\b""")
        val OTHER_DISPATCHER = Regex("""Dispatchers\.(Default|Unconfined)|limitedParallelism""")
        val HAND_BUILT_SERVER = Regex("ServerBuilder|GrpcServerFactory|GrpcServerConfigurer|permitKeepAlive")
        val HAND_BUILT_CHANNEL = Regex("ChannelBuilder|GrpcChannelFactory|GrpcChannelConfigurer|keepAlive|idleTimeout")
    }
}
