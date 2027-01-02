package com.hoppingmall.product.inventory.port

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.springframework.test.util.ReflectionTestUtils
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

@DisplayName("테스트용 TCP 중계의 연결 끊기")
@DisplayNameGeneration(ReplaceUnderscores::class)
class TcpRelayTest {

    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test
    fun 연결을_끊는_도중에_들어온_연결은_다음에_끊을_때_끊긴다() {
        ServerSocket(0, 50, loopback).use { target ->
            TcpRelay(target.localPort).use { relay ->
                val arrivals = mutableListOf<Socket>()
                openSocketsOf(relay).add(object : Socket() {
                    override fun close() {
                        if (arrivals.isEmpty()) arrivals.add(connectThrough(relay))
                    }
                })

                relay.dropConnections()
                relay.dropConnections()

                val arrivedWhileDropping = arrivals.single().apply { soTimeout = 5_000 }
                assertThat(arrivedWhileDropping.getInputStream().read()).isEqualTo(-1)
            }
        }
    }

    @Test
    fun 닫으면_새_연결을_받지_않고_포트가_바로_빈다() {
        ServerSocket(0, 50, loopback).use { target ->
            repeat(200) {
                val relay = TcpRelay(target.localPort)
                connectThrough(relay).use { target.accept().use { relay.close() } }

                assertThatThrownBy { Socket(loopback, relay.port).close() }.isInstanceOf(ConnectException::class.java)
                ServerSocket(relay.port, 50, loopback).close()
            }
        }
    }

    @Test
    fun 이어_주지_못하는_연결이_있어도_다음_연결을_이어_준다() {
        ServerSocket(0, 1, loopback).use { stuck ->
            ServerSocket(0, 50, loopback).use { target ->
                val waiting = fillBacklogOf(stuck)
                TcpRelay(stuck.localPort).use { relay ->
                    Socket(loopback, relay.port).use {
                        Thread.sleep(300)
                        relay.targetPort = target.localPort

                        Socket(loopback, relay.port).use {
                            target.soTimeout = 5_000
                            assertThatCode { target.accept().close() }.doesNotThrowAnyException()
                        }
                    }
                }
                waiting.forEach { it.close() }
            }
        }
    }

    private fun fillBacklogOf(server: ServerSocket): List<Socket> = buildList {
        repeat(50) {
            val waiting = Socket().also(::add)
            runCatching { waiting.connect(InetSocketAddress(loopback, server.localPort), 200) }.onFailure { return@buildList }
        }
    }

    private fun connectThrough(relay: TcpRelay): Socket {
        val before = relay.connectionsAccepted()
        return Socket(loopback, relay.port).also { await().until { relay.connectionsAccepted() > before } }
    }

    @Suppress("UNCHECKED_CAST")
    private fun openSocketsOf(relay: TcpRelay) = ReflectionTestUtils.getField(relay, "sockets") as MutableList<Socket>
}
