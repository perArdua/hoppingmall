package com.hoppingmall.consistency.api

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

@RestControllerAdvice
class ApiExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    private val snakeCase = PropertyNamingStrategies.SnakeCaseStrategy()

    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun handleValidation(ex: MethodArgumentNotValidException): ResponseEntity<ErrorResponse> {
        val errors = ex.bindingResult.fieldErrors.map {
            FieldErrorDetail(snakeCase.translate(it.field), it.defaultMessage ?: ApiError.INVALID_INPUT.message)
        }
        return ResponseEntity.badRequest().body(ErrorResponse.of(ApiError.INVALID_INPUT, errors = errors))
    }

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun handleUnreadable(ex: HttpMessageNotReadableException): ResponseEntity<ErrorResponse> =
        ResponseEntity.badRequest().body(ErrorResponse.of(ApiError.INVALID_INPUT))

    @ExceptionHandler(Exception::class)
    fun handleException(ex: Exception): ResponseEntity<ErrorResponse> {
        log.error("처리하지 못한 예외: {}", ex.message, ex)
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ErrorResponse.of(ApiError.INTERNAL_ERROR))
    }
}
