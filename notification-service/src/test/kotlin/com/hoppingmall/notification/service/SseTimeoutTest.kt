package com.hoppingmall.notification.service

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.AsyncEvent
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.mock.web.MockAsyncContext
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.async.WebAsyncUtils
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

@DisplayName("제한 시간이 지난 SSE 연결")
@DisplayNameGeneration(ReplaceUnderscores::class)
class SseTimeoutTest {

    private val repository = SseEmitterRepository()
    private val service = NotificationSseService(repository, mock(), ObjectMapper())

    @Test
    fun 제한_시간이_지나면_예외_없이_끝나고_저장소에서_빠진다() {
        val request = MockMvcBuilders.standaloneSetup(SubscribeController(service)).build()
            .perform(get("/subscribe"))
            .andReturn().request
        assertThat(repository.findByUserId(1L)).hasSize(1)

        val asyncContext = request.asyncContext as MockAsyncContext
        asyncContext.listeners.forEach { it.onTimeout(AsyncEvent(asyncContext)) }

        assertThat(WebAsyncUtils.getAsyncManager(request).concurrentResult).isNull()
        assertThat(repository.findByUserId(1L)).isEmpty()
    }

    @RestController
    class SubscribeController(private val service: NotificationSseService) {

        @GetMapping("/subscribe")
        fun subscribe(): SseEmitter = service.connect(1L)
    }
}
