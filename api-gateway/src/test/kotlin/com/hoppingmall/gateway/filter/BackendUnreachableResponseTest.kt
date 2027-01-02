package com.hoppingmall.gateway.filter

import com.sun.net.httpserver.HttpServer
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.SignatureAlgorithm
import io.jsonwebtoken.security.Keys
import io.micrometer.core.instrument.MeterRegistry
import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPromise
import io.netty.channel.ConnectTimeoutException
import io.netty.resolver.dns.DnsAddressResolverGroup
import io.netty.resolver.dns.SingletonDnsServerAddressStreamProvider
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import reactor.netty.http.client.HttpClient
import java.io.IOException
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.time.Duration
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "jwt.secret=${BackendUnreachableResponseTest.SECRET}",
        "gateway.rate-limit.enabled=false",
        "spring.cloud.gateway.httpclient.response-timeout=4s"
    ]
)
@DisplayName("뒷단에 연결할 수 없거나 응답이 늦을 때의 게이트웨이 응답")
@DisplayNameGeneration(ReplaceUnderscores::class)
@ExtendWith(OutputCaptureExtension::class)
class BackendUnreachableResponseTest {

    companion object {
        const val SECRET = "test-secret-key-for-testing-purposes-only-32chars!"
        private const val FRONT_ORIGIN = "http://localhost:3000"
        private const val REPLY_STATUS_HEADER = "X-Reply-Status"
        private const val FAILING_FILTER_HEADER = "X-Failing-Filter"
        private const val CONNECT_TIMEOUT_HOST = "192.0.2.1"
        private const val NO_ROUTE_HOST = "192.0.2.2"
        private const val UNREACHABLE_BODY =
            """{"code":"GW001","message":"서비스에 일시적으로 연결할 수 없습니다. 잠시 후 다시 시도해 주세요.","data":null}"""
        private const val TIMEOUT_BODY =
            """{"code":"GW002","message":"서비스가 제시간에 응답하지 않았습니다. 처리 결과를 확인한 뒤 다시 시도해 주세요.","data":null}"""

        private val closedPort: Int = ServerSocket(0).use { it.localPort }
        private val release = CountDownLatch(1)
        private val resetThenClosedRequests = AtomicInteger()

        private val backend: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/api/v1/users/login") { exchange ->
                val status = exchange.requestHeaders.getFirst(REPLY_STATUS_HEADER).toInt()
                val body = """{"code":"BACKEND","message":"뒷단의 답","data":null}""".toByteArray()
                exchange.responseHeaders.set("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                exchange.responseHeaders.set("Retry-After", "7")
                exchange.sendResponseHeaders(status, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            createContext("/api/v1/auth/refresh") { exchange ->
                release.await()
                exchange.close()
            }
            start()
        }

        private val cuttingServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { server ->
            acceptRequests(server) { socket, requestLine ->
                when {
                    requestLine.contains("/subscribe") -> socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
                        write("c\r\ndata:first\n\n\r\n".toByteArray())
                        flush()
                        Thread.sleep(500)
                    }
                    requestLine.contains("/reset") -> socket.setSoLinger(true, 0)
                }
            }
        }

        private val resetThenClosedServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { server ->
            acceptRequests(server) { socket, _ ->
                resetThenClosedRequests.incrementAndGet()
                server.close()
                socket.setSoLinger(true, 0)
            }
        }

        private val missingNameDns = DatagramSocket(0, InetAddress.getLoopbackAddress()).also { dns ->
            thread(isDaemon = true) {
                val packet = DatagramPacket(ByteArray(1024), 1024)
                try {
                    while (true) {
                        packet.length = 1024
                        dns.receive(packet)
                        packet.data[2] = 0x81.toByte()
                        packet.data[3] = 0x83.toByte()
                        dns.send(packet)
                    }
                } catch (_: SocketException) {
                }
            }
        }

        private fun acceptRequests(server: ServerSocket, reply: (Socket, String) -> Unit) {
            thread(isDaemon = true) {
                try {
                    while (true) {
                        server.accept().use { socket ->
                            val reader = socket.getInputStream().bufferedReader()
                            val requestLine = reader.readLine() ?: return@use
                            while (!reader.readLine().isNullOrEmpty()) continue
                            reply(socket, requestLine)
                        }
                    }
                } catch (_: SocketException) {
                }
            }
        }

        @JvmStatic
        @DynamicPropertySource
        fun routes(registry: DynamicPropertyRegistry) {
            registry.add("ROUTES_USER_SERVICE") { "http://127.0.0.1:${backend.address.port}" }
            registry.add("ROUTES_ORDER_SERVICE") { "http://127.0.0.1:$closedPort" }
            registry.add("ROUTES_PRODUCT_SERVICE") { "http://product-service.invalid:8083" }
            registry.add("ROUTES_PAYMENT_SERVICE") { "http://$CONNECT_TIMEOUT_HOST:8085" }
            registry.add("ROUTES_SETTLEMENT_SERVICE") { "http://$NO_ROUTE_HOST:8086" }
            registry.add("ROUTES_NOTIFICATION_SERVICE") { "http://127.0.0.1:${cuttingServer.localPort}" }
            registry.add("ROUTES_CONSISTENCY_MONITOR") { "http://127.0.0.1:${resetThenClosedServer.localPort}" }
        }

        @JvmStatic
        @AfterAll
        fun stopBackends() {
            release.countDown()
            backend.stop(0)
            cuttingServer.close()
            resetThenClosedServer.close()
            missingNameDns.close()
        }
    }

    @TestConfiguration
    class FailingNetworkConfig {
        @Bean
        fun failingNetworkHttpClient(): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any {
                if (bean !is HttpClient) return bean
                val dnsAddress = missingNameDns.localSocketAddress as InetSocketAddress
                return bean
                    .resolver { spec ->
                        spec.dnsAddressResolverGroupProvider { builder ->
                            DnsAddressResolverGroup(
                                builder.nameServerProvider(SingletonDnsServerAddressStreamProvider(dnsAddress)).searchDomains(emptyList())
                            )
                        }
                    }
                    .doOnChannelInit { _, channel, _ -> channel.pipeline().addFirst(FailingNetwork()) }
            }
        }

        @Bean
        fun failingFilter(): GlobalFilter = FailingFilter()
    }

    private class FailingNetwork : ChannelDuplexHandler() {
        override fun connect(ctx: ChannelHandlerContext, remote: SocketAddress, local: SocketAddress?, promise: ChannelPromise) {
            when ((remote as InetSocketAddress).address.hostAddress) {
                CONNECT_TIMEOUT_HOST -> promise.setFailure(ConnectTimeoutException("connection timed out after 2000 ms: $remote"))
                NO_ROUTE_HOST -> promise.setFailure(NoRouteToHostException("No route to host: $remote"))
                else -> ctx.connect(remote, local, promise)
            }
        }

        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            val linuxCause = if (cause is SocketException) IOException("recvAddress(..) failed: Connection reset by peer") else cause
            ctx.fireExceptionCaught(linuxCause)
        }
    }

    private class FailingFilter : GlobalFilter, Ordered {
        override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> =
            if (exchange.request.headers.containsKey(FAILING_FILTER_HEADER)) {
                Mono.error(ConnectException("Connection refused: redis"))
            } else {
                chain.filter(exchange)
            }

        override fun getOrder(): Int = RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER - 1
    }

    @Autowired
    private lateinit var webTestClient: WebTestClient

    @Autowired
    private lateinit var meterRegistry: MeterRegistry

    @LocalServerPort
    private var port: Int = 0

    private fun token(role: String = "BUYER"): String =
        Jwts.builder()
            .setSubject("42")
            .claim("role", role)
            .setExpiration(Date(System.currentTimeMillis() + 60_000))
            .signWith(Keys.hmacShaKeyFor(SECRET.toByteArray()), SignatureAlgorithm.HS256)
            .compact()

    private fun call(path: String, method: HttpMethod = HttpMethod.GET, role: String = "BUYER", vararg headers: Pair<String, String>) =
        webTestClient.mutate().responseTimeout(Duration.ofSeconds(20)).build()
            .method(method)
            .uri(path)
            .header("Authorization", "Bearer ${token(role)}")
            .headers { target -> headers.forEach { (name, value) -> target.set(name, value) } }
            .exchange()

    private fun WebTestClient.ResponseSpec.expectBodyText(expected: String) {
        expectHeader().contentType(MediaType.APPLICATION_JSON)
        assertThat(expectBody(String::class.java).returnResult().responseBody).isEqualTo(expected)
    }

    private fun WebTestClient.ResponseSpec.expectDefaultServerError() {
        expectStatus().isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR)
            .expectBody()
            .jsonPath("$.error").isEqualTo("Internal Server Error")
            .jsonPath("$.code").doesNotExist()
    }

    private fun WebTestClient.ResponseSpec.expectServerErrorWithoutCode() {
        val result = expectStatus().isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR)
            .expectBody(String::class.java)
            .returnResult()
        assertThat(result.responseBody.orEmpty()).doesNotContain("\"code\"")
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "연결 거부, /api/v1/orders",
        "이름 조회 실패, /api/v1/products/1",
        "연결 시간 초과, /api/v1/payments/1",
        "호스트까지 경로 없음, /api/v1/seller/settlements"
    )
    fun 뒷단에_연결할_수_없으면_503과_공통_형식의_본문을_준다(cause: String, path: String) {
        call(path)
            .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
            .expectHeader().doesNotExist("Retry-After")
            .expectHeader().exists("X-Trace-Id")
            .expectBodyText(UNREACHABLE_BODY)
    }

    @Test
    fun 응답_본문을_고쳐_쓰는_API_문서_라우트도_연결할_수_없으면_같은_503을_준다() {
        call("/v3/api-docs/order-service", role = "ADMIN")
            .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
            .expectBodyText(UNREACHABLE_BODY)
    }

    @Test
    fun 뒷단이_제시간에_응답하지_않으면_504와_공통_형식의_본문을_준다() {
        call("/api/v1/auth/refresh", HttpMethod.POST)
            .expectStatus().isEqualTo(HttpStatus.GATEWAY_TIMEOUT)
            .expectHeader().doesNotExist("Retry-After")
            .expectBodyText(TIMEOUT_BODY)
    }

    @ParameterizedTest
    @CsvSource(
        "GET, /api/v1/orders, 503",
        "POST, /api/v1/auth/refresh, 504"
    )
    fun 허용_출처는_503과_504의_본문을_읽을_수_있다(method: String, path: String, status: Int) {
        call(path, HttpMethod.valueOf(method), headers = arrayOf("Origin" to FRONT_ORIGIN))
            .expectStatus().isEqualTo(status)
            .expectHeader().valueEquals("Access-Control-Allow-Origin", FRONT_ORIGIN)
            .expectHeader().valueEquals("Access-Control-Allow-Credentials", "true")
    }

    @ParameterizedTest
    @ValueSource(strings = ["/api/v1/notifications/close", "/api/v1/notifications/reset"])
    fun 요청을_보낸_뒤_연결이_끊기면_처리됐을_수_있어_500으로_둔다(path: String) {
        call(path).expectServerErrorWithoutCode()
    }

    @Test
    fun 요청을_보낸_뒤_연결이_끊기고_다시_연결하지_못해도_500으로_둔다() {
        call("/api/v1/violations", role = "ADMIN").expectServerErrorWithoutCode()

        assertThat(resetThenClosedRequests.get()).isEqualTo(1)
    }

    @ParameterizedTest
    @ValueSource(ints = [404, 429, 500, 503, 504])
    fun 뒷단이_직접_준_오류는_상태와_헤더와_본문을_그대로_넘긴다(status: Int) {
        call("/api/v1/users/login", HttpMethod.POST, headers = arrayOf(REPLY_STATUS_HEADER to status.toString()))
            .expectStatus().isEqualTo(status)
            .expectHeader().valueEquals("Retry-After", "7")
            .expectBodyText("""{"code":"BACKEND","message":"뒷단의 답","data":null}""")
    }

    @Test
    fun 라우팅_앞의_필터가_낸_연결_실패는_서비스_연결_실패로_바꾸지_않는다() {
        call("/api/v1/orders", headers = arrayOf(FAILING_FILTER_HEADER to "true")).expectDefaultServerError()
    }

    @Test
    fun 라우트가_없는_경로는_404로_둔다() {
        call("/no-such-route")
            .expectStatus().isNotFound
            .expectBody().jsonPath("$.code").doesNotExist()
    }

    @Test
    fun 이미_나간_SSE_응답이_끊기면_오류_본문을_덧붙이지_않는다() {
        val received = Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().write(
                ("GET /api/v1/notifications/subscribe HTTP/1.1\r\nHost: localhost\r\n" +
                    "Authorization: Bearer ${token()}\r\nConnection: close\r\n\r\n").toByteArray()
            )
            val bytes = StringBuilder()
            try {
                val buffer = ByteArray(1024)
                while (true) {
                    val read = socket.getInputStream().read(buffer)
                    if (read < 0) break
                    bytes.append(String(buffer, 0, read))
                }
            } catch (_: SocketException) {
            }
            bytes.toString()
        }

        assertThat(received).startsWith("HTTP/1.1 200").contains("data:first")
        assertThat(received.split("HTTP/1.1")).hasSize(2)
        assertThat(received).doesNotContain("\"code\"", "\"status\"")
    }

    @Test
    fun 원인과_라우트를_WARN_한_줄로_남기고_토큰과_쿼리는_남기지_않는다(output: CapturedOutput) {
        call("/api/v1/orders?keyword=private-query")
            .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)

        val lines = output.all.lines().filter { it.contains("order-service-orders") }
        assertThat(lines).hasSize(1)
        assertThat(lines.single()).contains("WARN", "GET", "/api/v1/orders", "Exception", "127.0.0.1:$closedPort")
        assertThat(output.all).doesNotContain("Server Error for HTTP", "private-query", token().substringBefore('.'))
    }

    @ParameterizedTest
    @CsvSource(
        "/api/v1/orders/1, 503",
        "/api/v1/auth/refresh, 504"
    )
    fun 요청_지표에_클라이언트가_받은_상태가_남는다(path: String, status: String) {
        call(path, HttpMethod.DELETE).expectStatus().isEqualTo(status.toInt())

        await().atMost(Duration.ofSeconds(5)).untilAsserted {
            val timers = meterRegistry.find("http.server.requests").tag("method", "DELETE").tag("status", status).timers()
            assertThat(timers.sumOf { it.count() }).isEqualTo(1)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "/api/v1/products/1, product-service-products, 503, UnknownHostException",
        "/api/v1/payments/1, payment-service-payments, 503, ConnectTimeoutException",
        "/api/v1/auth/refresh, user-service-public, 504, ResponseStatusException"
    )
    fun 뒷단_호출_관측은_실패를_기록하고_닫히며_요청_지표에도_같은_예외가_남는다(path: String, route: String, status: String, error: String) {
        fun backendFailures() = meterRegistry.find("http.client.requests")
            .tag("spring.cloud.gateway.route.id", route).tag("error", error).timers().sumOf { it.count() }
        fun requestFailures() = meterRegistry.find("http.server.requests")
            .tag("method", "PUT").tag("status", status).tag("exception", error).timers().sumOf { it.count() }
        val backendFailuresBefore = backendFailures()
        val requestFailuresBefore = requestFailures()

        call(path, HttpMethod.PUT).expectStatus().isEqualTo(status.toInt())

        await().atMost(Duration.ofSeconds(5)).untilAsserted {
            assertThat(meterRegistry.find("http.client.requests.active").longTaskTimers().sumOf { it.activeTasks() }).isZero()
            assertThat(backendFailures()).isEqualTo(backendFailuresBefore + 1)
            assertThat(requestFailures()).isEqualTo(requestFailuresBefore + 1)
        }
    }
}
