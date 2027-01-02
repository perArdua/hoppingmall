package com.hoppingmall.order.port

import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

@DisplayName("테스트용 중계의 연결 끊기와 다시 열기")
@DisplayNameGeneration(ReplaceUnderscores::class)
class CuttableRelayTest {

    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test
    fun 닫으면_새_연결을_받지_않고_포트가_바로_빈다() {
        ServerSocket(0, 50, loopback).use { target ->
            repeat(200) {
                CuttableRelay(target.localPort).use { relay ->
                    Socket(loopback, relay.port).use { target.accept().use { relay.close() } }

                    assertThatThrownBy { Socket(loopback, relay.port).close() }.isInstanceOf(ConnectException::class.java)
                    relay.open()
                }
            }
        }
    }

    @Test
    fun 이어_주지_못하는_연결이_있어도_다음_연결을_이어_준다() {
        ServerSocket(0, 1, loopback).use { stuck ->
            ServerSocket(0, 50, loopback).use { target ->
                val waiting = fillBacklogOf(stuck)
                CuttableRelay(stuck.localPort).use { relay ->
                    Socket(loopback, relay.port).use {
                        Thread.sleep(300)
                        relay.targetPort = target.localPort

                        Socket(loopback, relay.port).use {
                            target.soTimeout = 1_000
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
}
