package com.hoppingmall.product.support

import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.redisson.api.RLock
import org.redisson.api.RedissonClient
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean

@TestConfiguration(proxyBeanMethods = false)
class TestRedissonConfig {

    @Bean
    fun redissonClient(): RedissonClient {
        val lock = mock<RLock>(stubOnly = true) {
            on { tryLock(any(), any(), any()) } doReturn true
            on { isHeldByCurrentThread } doReturn true
        }
        return mock<RedissonClient>(stubOnly = true) {
            on { getLock(any<String>()) } doReturn lock
        }
    }
}
