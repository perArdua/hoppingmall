package com.hoppingmall.common.grpc

import org.assertj.core.api.Assertions.assertThatThrownBy
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration

@DisplayName("상대가 사라진 것처럼 만드는 중계 서버")
@DisplayNameGeneration(ReplaceUnderscores::class)
class VanishingPeerRelayTest {

    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test
    fun 닫으면_새_연결을_받지_않고_포트가_바로_빈다() {
        ServerSocket(0, 50, loopback).use { target ->
            repeat(200) {
                val relay = VanishingPeerRelay(target.localPort)
                Socket(loopback, relay.port).use { target.accept().use { relay.close() } }

                assertThatThrownBy { Socket(loopback, relay.port).close() }.isInstanceOf(ConnectException::class.java)
                ServerSocket(relay.port, 50, loopback).close()
            }
        }
    }

    @Test
    fun 이어_주지_못하는_연결이_있어도_다음_연결을_받는다() {
        ServerSocket(0, 1, loopback).use { stuck ->
            val waiting = fillBacklogOf(stuck)
            VanishingPeerRelay(stuck.localPort).use { relay ->
                Socket(loopback, relay.port).use {
                    Socket(loopback, relay.port).use {
                        await().atMost(Duration.ofSeconds(1)).until { relay.acceptedConnections == 2 }
                    }
                }
            }
            waiting.forEach { it.close() }
        }
    }

    private fun fillBacklogOf(server: ServerSocket): List<Socket> = buildList {
        repeat(50) {
            val waiting = Socket().also(::add)
            runCatching { waiting.connect(InetSocketAddress(loopback, server.localPort), 200) }.onFailure { return@buildList }
        }
    }
}
