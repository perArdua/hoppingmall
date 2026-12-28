package com.hoppingmall.order.port

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig
import java.time.Duration

@DisplayName("HTTP로 보내는 결제 취소 명령이 지키는 약속")
@SpringJUnitConfig(classes = [HttpCommandTransport::class], initializers = [ConfigDataApplicationContextInitializer::class])
class HttpPaymentCommandPortContractTest : PaymentCommandPortContract() {

    @Test
    fun 연결은_2초까지_답은_5초까지만_기다린다() {
        assertThat(connectTimeoutOf(port)).isEqualTo(Duration.ofSeconds(2))
        assertThat(readTimeoutOf(port)).isEqualTo(Duration.ofSeconds(5))
    }
}
