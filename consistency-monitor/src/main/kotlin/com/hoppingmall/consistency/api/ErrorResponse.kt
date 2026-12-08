package com.hoppingmall.consistency.api

import com.fasterxml.jackson.annotation.JsonInclude

data class ErrorResponse(
    val code: String,
    val message: String,
    val data: Any? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val errors: List<FieldErrorDetail>? = null
) {
    companion object {
        fun of(error: ApiError, data: Any? = null, errors: List<FieldErrorDetail>? = null): ErrorResponse =
            ErrorResponse(code = error.code, message = error.message, data = data, errors = errors)
    }
}

data class FieldErrorDetail(
    val field: String,
    val reason: String
)

enum class ApiError(val code: String, val message: String) {
    INVALID_INPUT("C001", "잘못된 입력입니다."),
    UNAUTHORIZED("A001", "인증이 필요합니다."),
    FORBIDDEN("A002", "접근 권한이 없습니다."),
    VIOLATION_NOT_FOUND("CM001", "위반을 찾을 수 없습니다."),
    VIOLATION_ALREADY_RESOLVED("CM002", "이미 닫힌 위반입니다."),
    INTERNAL_ERROR("S001", "서버 내부 오류입니다.");

    val json: String
        get() = """{"code":"$code","message":"$message","data":null}"""
}
