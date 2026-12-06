package com.hoppingmall.gateway.config

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ClassPathResource
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.ReactiveValueOperations
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.reactive.server.WebTestClient
import org.yaml.snakeyaml.Yaml
import reactor.core.publisher.Mono
import java.time.Duration

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["jwt.secret=test-secret-key-for-testing-purposes-only-32chars!"]
)
@DisplayName("게이트웨이 CORS 노출 헤더")
@DisplayNameGeneration(ReplaceUnderscores::class)
class CorsExposedHeadersTest {

    companion object {
        private const val FRONT_ORIGIN = "http://localhost:3000"
        private const val LOGIN_LIMIT_EXCEEDED = 6L
        private val EXPOSED_HEADERS = listOf("Retry-After", "X-RateLimit-Limit", "X-RateLimit-Remaining")
    }

    @Autowired
    private lateinit var webTestClient: WebTestClient

    @MockitoBean
    private lateinit var redisTemplate: ReactiveStringRedisTemplate

    private val valueOps: ReactiveValueOperations<String, String> = mock()

    @BeforeEach
    fun setUp() {
        whenever(redisTemplate.opsForValue()).thenReturn(valueOps)
        whenever(valueOps.increment(any())).thenReturn(Mono.just(LOGIN_LIMIT_EXCEEDED))
        whenever(redisTemplate.expire(any(), any<Duration>())).thenReturn(Mono.just(true))
    }

    private fun exposedHeadersOf(headers: List<String>?): List<String> =
        headers.orEmpty().flatMap { it.split(",") }.map { it.trim().lowercase() }.filter { it.isNotEmpty() }

    @Test
    fun 허용_출처가_받은_429는_Retry_After와_요청_한도_헤더를_JS에_노출한다() {
        val result = webTestClient.post().uri("/api/v1/users/login")
            .header("Origin", FRONT_ORIGIN)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"email":"a@b.com","password":"x"}""")
            .exchange()
            .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
            .expectHeader().valueEquals("Access-Control-Allow-Origin", FRONT_ORIGIN)
            .expectHeader().exists("Retry-After")
            .returnResult(String::class.java)

        val exposed = result.responseHeaders["Access-Control-Expose-Headers"]
        assertThat(exposedHeadersOf(exposed))
            .containsExactlyInAnyOrderElementsOf(EXPOSED_HEADERS.map { it.lowercase() })
        assertThat(exposed.orEmpty()).hasSize(1)
    }

    @Test
    fun 허용하지_않은_출처에는_노출_헤더를_주지_않는다() {
        val result = webTestClient.post().uri("/api/v1/users/login")
            .header("Origin", "https://evil.example")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"email":"a@b.com","password":"x"}""")
            .exchange()
            .expectStatus().isForbidden
            .returnResult(String::class.java)

        assertThat(result.responseHeaders["Access-Control-Expose-Headers"]).isNull()
    }

    @ParameterizedTest
    @ValueSource(strings = ["application.yml", "application-docker.yml", "application-k8s.yml"])
    fun 모든_프로필이_같은_노출_헤더_목록을_쓴다(file: String) {
        assertThat(exposedHeadersIn(file)).isEqualTo(EXPOSED_HEADERS)
    }

    @Suppress("UNCHECKED_CAST")
    private fun exposedHeadersIn(file: String): List<String>? {
        val root = ClassPathResource(file).inputStream.use { Yaml().loadAll(it).first() as Map<String, Any?> }
        val gateway = ((root["spring"] as Map<String, Any?>)["cloud"] as Map<String, Any?>)["gateway"] as Map<String, Any?>
        val cors = (gateway["globalcors"] as Map<String, Any?>)["cors-configurations"] as Map<String, Any?>
        return (cors["[/**]"] as Map<String, Any?>)["exposedHeaders"] as List<String>?
    }
}
