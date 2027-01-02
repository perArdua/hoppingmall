package com.hoppingmall.dlq.service

import com.hoppingmall.dlq.domain.DLQMessage
import com.hoppingmall.dlq.domain.DLQStatus
import com.hoppingmall.dlq.exception.DLQErrorCode

enum class DLQRetryOutcome(val errorCode: DLQErrorCode?) {
    SUCCEEDED(null),
    NOT_FOUND(DLQErrorCode.DLQ_MESSAGE_NOT_FOUND),
    NOT_RETRYABLE(DLQErrorCode.DLQ_MESSAGE_NOT_RETRYABLE),
    IN_PROGRESS(DLQErrorCode.DLQ_RETRY_IN_PROGRESS),
    FAILED(DLQErrorCode.DLQ_MESSAGE_FAILED),
    RESCHEDULED(DLQErrorCode.DLQ_RETRY_UNAVAILABLE);

    companion object {
        fun afterFailedAttempt(message: DLQMessage?): DLQRetryOutcome =
            if (message?.status == DLQStatus.FAILED) FAILED else RESCHEDULED
    }
}
