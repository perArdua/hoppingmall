package com.hoppingmall.payment.port

import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.springframework.test.util.ReflectionTestUtils
import java.net.InetAddress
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
    fun 닫은_포트를_바로_다시_열_수_있다() {
        ServerSocket(0, 50, loopback).use { target ->
            repeat(20) {
                val relay = TcpRelay(target.localPort)
                connectThrough(relay).use { relay.close() }

                TcpRelay(target.localPort, relay.port).close()
            }
        }
    }

    private fun connectThrough(relay: TcpRelay): Socket {
        val before = relay.connectionsAccepted()
        return Socket(loopback, relay.port).also { await().until { relay.connectionsAccepted() > before } }
    }

    @Suppress("UNCHECKED_CAST")
    private fun openSocketsOf(relay: TcpRelay) = ReflectionTestUtils.getField(relay, "sockets") as MutableList<Socket>
}
