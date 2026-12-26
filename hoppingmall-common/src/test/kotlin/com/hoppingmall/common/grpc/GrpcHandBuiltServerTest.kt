package com.hoppingmall.common.grpc

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import java.io.File

@DisplayName("공통 설정을 거치지 않는 gRPC 서버")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcHandBuiltServerTest {

    @Test
    fun 어느_모듈의_main_코드도_gRPC_서버를_직접_만들거나_허용_간격을_따로_정하지_않는다() {
        val modules = checkNotNull(File("..").listFiles()).filter { it.resolve("src/main").isDirectory }
        assertThat(modules.map { it.name })
            .contains("hoppingmall-common", "order-service", "payment-service", "product-service", "user-service")

        val handBuilt = modules
            .flatMap { module -> module.resolve("src/main").walk().filter { it.extension in setOf("kt", "java") } }
            .filter { HAND_BUILT_SERVER.containsMatchIn(it.readText()) }

        assertThat(handBuilt.map { it.name }).containsExactly("GrpcServerKeepAliveConfig.kt")
    }

    private companion object {
        val HAND_BUILT_SERVER = Regex("ServerBuilder|GrpcServerFactory|GrpcServerConfigurer|permitKeepAlive")
    }
}
