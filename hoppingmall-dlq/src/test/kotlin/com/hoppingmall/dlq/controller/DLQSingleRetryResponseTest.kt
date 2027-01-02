package com.hoppingmall.dlq.controller

import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.dlq.domain.DLQMessage
import com.hoppingmall.dlq.domain.DLQStatus
import com.hoppingmall.dlq.domain.repository.DLQMessageRepository
import com.hoppingmall.dlq.metrics.DLQMetrics
import com.hoppingmall.dlq.publisher.DLQMessagePublisher
import com.hoppingmall.dlq.publisher.NoOpDLQMessagePublisher
import com.hoppingmall.dlq.service.DLQCommandService
import com.hoppingmall.dlq.service.DLQQueryService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.util.Optional

@DisplayName("DLQ 메시지 한 건 재처리의 응답 상태와 오류 코드")
@DisplayNameGeneration(ReplaceUnderscores::class)
class DLQSingleRetryResponseTest {

    private val repository: DLQMessageRepository = mock()
    private val publisher: DLQMessagePublisher = mock()

    private fun mockMvc(messagePublisher: DLQMessagePublisher = publisher): MockMvc =
        MockMvcBuilders.standaloneSetup(
            DLQController(
                DLQCommandService(repository, messagePublisher, mock<DLQMetrics>()),
                DLQQueryService(repository)
            )
        )
            .setControllerAdvice(GlobalExceptionHandler())
            .build()

    @BeforeEach
    fun setUp() {
        whenever(repository.claimForRetry(any(), any(), any(), any())).thenReturn(1)
    }

    @Test
    fun 재발행에_성공하면_200_SUCCESS다() {
        val message = givenMessage(DLQStatus.PENDING)
        whenever(publisher.publish(any(), any(), any())).thenReturn(true)

        mockMvc().post(RETRY_URI).andExpect {
            status { isOk() }
            jsonPath("$.code") { value("SUCCESS") }
            jsonPath("$.data") { value("DLQ 메시지 재처리 성공: ID $MESSAGE_ID") }
        }
        assertThat(message.status).isEqualTo(DLQStatus.PROCESSED)
    }

    @Test
    fun 없는_id면_404_DLQ001이다() {
        whenever(repository.findById(MESSAGE_ID)).thenReturn(Optional.empty())

        mockMvc().post(RETRY_URI).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("DLQ001") }
            jsonPath("$.data") { doesNotExist() }
        }
        verify(publisher, never()).publish(any(), any(), any())
    }

    @ParameterizedTest
    @EnumSource(value = DLQStatus::class, names = ["PROCESSED", "RETRYING"])
    fun PENDING도_FAILED도_아니면_409_DLQ002이고_상태는_그대로다(status: DLQStatus) {
        val message = givenMessage(status)

        mockMvc().post(RETRY_URI).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DLQ002") }
        }
        assertThat(message.status).isEqualTo(status)
        verify(publisher, never()).publish(any(), any(), any())
    }

    @Test
    fun 자동_재시도를_다_쓴_FAILED를_관리자가_다시_돌려_성공하면_200이고_PROCESSED로_바뀐다() {
        val message = givenMessage(DLQStatus.FAILED, retryCount = DLQCommandService.MAX_RETRY_COUNT)
        whenever(publisher.publish(any(), any(), any())).thenReturn(true)

        mockMvc().post(RETRY_URI).andExpect {
            status { isOk() }
            jsonPath("$.code") { value("SUCCESS") }
        }
        assertThat(message.status).isEqualTo(DLQStatus.PROCESSED)
        verify(publisher, times(1)).publish(any(), any(), any())
    }

    @Test
    fun 자동_재시도를_다_쓴_FAILED를_다시_돌려_또_실패하면_409_DLQ004이고_FAILED로_남아_다시_돌릴_수_있다() {
        val message = givenMessage(DLQStatus.FAILED, retryCount = DLQCommandService.MAX_RETRY_COUNT)
        whenever(publisher.publish(any(), any(), any())).thenReturn(false, true)

        mockMvc().post(RETRY_URI).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DLQ004") }
        }
        assertThat(message.status).isEqualTo(DLQStatus.FAILED)
        assertThat(message.retryCount).isEqualTo(DLQCommandService.MAX_RETRY_COUNT + 1)

        mockMvc().post(RETRY_URI).andExpect { status { isOk() } }
        assertThat(message.status).isEqualTo(DLQStatus.PROCESSED)
    }

    @Test
    fun 다른_관리자가_먼저_집은_FAILED면_409_DLQ003이고_재발행하지_않는다() {
        givenMessage(DLQStatus.FAILED, retryCount = DLQCommandService.MAX_RETRY_COUNT)
        whenever(repository.claimForRetry(any(), any(), any(), any())).thenReturn(0)

        mockMvc().post(RETRY_URI).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DLQ003") }
        }
        verify(publisher, never()).publish(any(), any(), any())
    }

    @Test
    fun 다른_인스턴스가_먼저_집었으면_409_DLQ003이다() {
        givenMessage(DLQStatus.PENDING)
        whenever(repository.claimForRetry(any(), any(), any(), any())).thenReturn(0)

        mockMvc().post(RETRY_URI).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DLQ003") }
        }
        verify(publisher, never()).publish(any(), any(), any())
    }

    @Test
    fun 재시도_횟수를_다_써서_FAILED로_바뀌면_409_DLQ004다() {
        val message = givenMessage(DLQStatus.PENDING, retryCount = DLQCommandService.MAX_RETRY_COUNT)

        mockMvc().post(RETRY_URI).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DLQ004") }
        }
        assertThat(message.status).isEqualTo(DLQStatus.FAILED)
    }

    @Test
    fun 재발행_수단이_없어_FAILED로_바뀌면_409_DLQ004다() {
        val message = givenMessage(DLQStatus.PENDING)

        mockMvc(NoOpDLQMessagePublisher()).post(RETRY_URI).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DLQ004") }
        }
        assertThat(message.status).isEqualTo(DLQStatus.FAILED)
    }

    @Test
    fun 재발행이_실패해_다시_대기로_돌아가면_503_DLQ005다() {
        val message = givenMessage(DLQStatus.PENDING)
        whenever(publisher.publish(any(), any(), any())).thenReturn(false)

        mockMvc().post(RETRY_URI).andExpect {
            status { isServiceUnavailable() }
            jsonPath("$.code") { value("DLQ005") }
        }
        assertThat(message.status).isEqualTo(DLQStatus.PENDING)
        assertThat(message.retryCount).isEqualTo(1)
    }

    @Test
    fun 재발행_중_예외로_다시_대기로_돌아가면_503_DLQ005다() {
        val message = givenMessage(DLQStatus.PENDING)
        whenever(publisher.publish(any(), any(), any())).thenThrow(IllegalStateException("broker down"))

        mockMvc().post(RETRY_URI).andExpect {
            status { isServiceUnavailable() }
            jsonPath("$.code") { value("DLQ005") }
        }
        assertThat(message.status).isEqualTo(DLQStatus.PENDING)
    }

    @Test
    fun 마지막_재시도에서_재발행이_실패해_FAILED로_바뀌면_409_DLQ004다() {
        val message = givenMessage(DLQStatus.PENDING, retryCount = DLQCommandService.MAX_RETRY_COUNT - 1)
        whenever(publisher.publish(any(), any(), any())).thenReturn(false)

        mockMvc().post(RETRY_URI).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DLQ004") }
        }
        assertThat(message.status).isEqualTo(DLQStatus.FAILED)
    }

    private fun givenMessage(status: DLQStatus, retryCount: Int = 0): DLQMessage {
        val message = DLQMessage(
            originalTopic = "payment",
            originalPartition = 0,
            originalOffset = 10L,
            originalKey = "key",
            originalValue = "value",
            exceptionMessage = "java.lang.RuntimeException: boom",
            errorTimestamp = 0L
        ).apply {
            this.status = status
            this.retryCount = retryCount
        }
        val idField = DLQMessage::class.java.superclass.getDeclaredField("id")
        idField.isAccessible = true
        idField.set(message, MESSAGE_ID)
        whenever(repository.findById(MESSAGE_ID)).thenReturn(Optional.of(message))
        return message
    }

    companion object {
        private const val MESSAGE_ID = 42L
        private const val RETRY_URI = "/api/v1/admin/dlq/retry/message/42"
    }
}
