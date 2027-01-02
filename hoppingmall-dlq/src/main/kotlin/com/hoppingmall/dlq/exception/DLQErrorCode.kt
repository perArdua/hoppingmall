package com.hoppingmall.dlq.exception

import com.hoppingmall.common.ErrorCode
import org.springframework.http.HttpStatus

enum class DLQErrorCode(
    override val code: String,
    override val message: String,
    override val status: HttpStatus
) : ErrorCode {
    DLQ_MESSAGE_NOT_FOUND("DLQ001", "DLQ 메시지를 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    DLQ_MESSAGE_NOT_RETRYABLE("DLQ002", "대기(PENDING) 또는 실패(FAILED) 상태인 DLQ 메시지만 재처리할 수 있습니다.", HttpStatus.CONFLICT),
    DLQ_RETRY_IN_PROGRESS("DLQ003", "다른 요청이 이 DLQ 메시지를 재처리하고 있습니다.", HttpStatus.CONFLICT),
    DLQ_MESSAGE_FAILED("DLQ004", "DLQ 메시지를 재처리하지 못해 FAILED로 두었습니다. 메모의 원인을 확인해 주세요.", HttpStatus.CONFLICT),
    DLQ_RETRY_UNAVAILABLE("DLQ005", "DLQ 메시지를 재처리하지 못해 다시 대기 상태로 두었습니다. 잠시 후 다시 시도해 주세요.", HttpStatus.SERVICE_UNAVAILABLE)
}
