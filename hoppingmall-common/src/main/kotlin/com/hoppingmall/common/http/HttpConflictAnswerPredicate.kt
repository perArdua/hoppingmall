package com.hoppingmall.common.http

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.web.client.HttpClientErrorException
import java.util.function.Predicate

open class HttpConflictAnswerPredicate(vararg answerCodes: String) : Predicate<Throwable> {

    private val answerCodes: Set<String> = answerCodes.toSet()

    override fun test(throwable: Throwable): Boolean {
        if (throwable !is HttpClientErrorException.Conflict) return false
        val code = errorCode(throwable) ?: return false
        return code in answerCodes
    }

    private fun errorCode(conflict: HttpClientErrorException.Conflict): String? =
        runCatching { errorBodyReader.readTree(conflict.responseBodyAsString).path("code").textValue() }.getOrNull()

    companion object {
        private val errorBodyReader = ObjectMapper()
    }
}
