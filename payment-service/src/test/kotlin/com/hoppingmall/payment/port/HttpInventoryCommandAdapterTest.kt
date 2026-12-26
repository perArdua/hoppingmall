package com.hoppingmall.payment.port

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.RestTemplate

@DisplayName("HttpInventoryCommandAdapter")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class HttpInventoryCommandAdapterTest {

    private val restTemplate = RestTemplate()
    private val server = MockRestServiceServer.createServer(restTemplate)
    private val adapter = HttpInventoryCommandAdapter("http://localhost:8083", restTemplate)

    @Test
    fun 재고_복구_성공_시_정상_완료된다() {
        server.expect(requestTo("http://localhost:8083/internal/api/v1/inventory/10/increase?quantity=5"))
            .andExpect(method(HttpMethod.POST))
            .andExpect(header("X-Request-Key", "refund-1-item-1"))
            .andRespond(withSuccess("", MediaType.APPLICATION_JSON))

        assertDoesNotThrow { adapter.increaseStock(10L, 5, "refund-1-item-1") }
        server.verify()
    }

    @Test
    fun 재고_복구_실패_시_예외를_던진다() {
        server.expect(requestTo("http://localhost:8083/internal/api/v1/inventory/10/increase?quantity=5"))
            .andExpect(method(HttpMethod.POST))
            .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR))

        assertThatThrownBy { adapter.increaseStock(10L, 5, "refund-1-item-1") }
            .isInstanceOf(HttpServerErrorException::class.java)

        server.verify()
    }
}
