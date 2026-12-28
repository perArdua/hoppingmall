package com.hoppingmall.payment.port

import org.springframework.http.client.support.HttpAccessor
import org.springframework.test.util.AopTestUtils
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.web.client.RestTemplate
import java.net.http.HttpClient
import java.time.Duration

fun connectTimeoutOf(httpAdapter: Any): Duration? =
    (ReflectionTestUtils.getField(requestFactoryOf(httpAdapter), "httpClient") as HttpClient).connectTimeout().orElse(null)

fun readTimeoutOf(httpAdapter: Any): Duration? =
    ReflectionTestUtils.getField(requestFactoryOf(httpAdapter), "readTimeout") as Duration?

private fun requestFactoryOf(httpAdapter: Any): Any {
    val adapter = AopTestUtils.getUltimateTargetObject<Any>(httpAdapter)
    val restTemplate = ReflectionTestUtils.getField(adapter, "restTemplate") as RestTemplate
    return ReflectionTestUtils.getField(restTemplate, HttpAccessor::class.java, "requestFactory")!!
}
