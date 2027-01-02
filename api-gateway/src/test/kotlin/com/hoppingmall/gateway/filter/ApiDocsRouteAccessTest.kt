package com.hoppingmall.gateway.filter

import com.sun.net.httpserver.HttpServer
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.SignatureAlgorithm
import io.jsonwebtoken.security.Keys
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import java.net.InetSocketAddress
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "jwt.secret=${ApiDocsRouteAccessTest.SECRET}",
        "gateway.rate-limit.enabled=false"
    ]
)
@DisplayName("게이트웨이를 거치는 서비스 API 문서 접근")
@DisplayNameGeneration(ReplaceUnderscores::class)
class ApiDocsRouteAccessTest {

    companion object {
        const val SECRET = "test-secret-key-for-testing-purposes-only-32chars!"

        private const val API_DOCS = """{"openapi":"3.1.0","paths":{"/api/v1/orders":{}}}"""

        private val backendPaths = CopyOnWriteArrayList<String>()

        private val backend: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                backendPaths.add(exchange.requestURI.path)
                val body = API_DOCS.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            val backendUrl = "http://127.0.0.1:${backend.address.port}"
            listOf("USER", "PRODUCT", "ORDER", "PAYMENT", "SETTLEMENT", "NOTIFICATION").forEach { service ->
                registry.add("ROUTES_${service}_SERVICE") { backendUrl }
            }
        }

        @JvmStatic
        @AfterAll
        fun stopBackend() {
            backend.stop(0)
        }
    }

    @Autowired
    private lateinit var webTestClient: WebTestClient

    @BeforeEach
    fun setUp() {
        backendPaths.clear()
    }

    private fun buildToken(subject: String, role: String): String =
        Jwts.builder()
            .setSubject(subject)
            .claim("role", role)
            .setExpiration(Date(System.currentTimeMillis() + 60_000))
            .signWith(Keys.hmacShaKeyFor(SECRET.toByteArray()), SignatureAlgorithm.HS256)
            .compact()

    @ParameterizedTest
    @ValueSource(strings = ["user-service", "product-service", "order-service", "payment-service", "settlement-service", "notification-service"])
    fun 인증_없이_서비스_API_문서를_요청하면_401이고_뒷단에_닿지_않는다(service: String) {
        webTestClient.get()
            .uri("/v3/api-docs/$service")
            .exchange()
            .expectStatus().isUnauthorized

        assertThat(backendPaths).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = ["BUYER", "SELLER"])
    fun ADMIN이_아닌_토큰으로_서비스_API_문서를_요청하면_403이고_뒷단에_닿지_않는다(role: String) {
        webTestClient.get()
            .uri("/v3/api-docs/order-service")
            .header("Authorization", "Bearer ${buildToken("42", role)}")
            .exchange()
            .expectStatus().isForbidden

        assertThat(backendPaths).isEmpty()
    }

    @Test
    fun ADMIN_토큰이면_서비스가_준_API_문서를_그대로_받는다() {
        webTestClient.get()
            .uri("/v3/api-docs/order-service")
            .header("Authorization", "Bearer ${buildToken("1", "ADMIN")}")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .value { assertThat(it).isEqualTo(API_DOCS) }

        assertThat(backendPaths).containsExactly("/v3/api-docs")
    }
}
