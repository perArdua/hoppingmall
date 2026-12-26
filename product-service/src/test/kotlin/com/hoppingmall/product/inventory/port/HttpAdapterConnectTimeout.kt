package com.hoppingmall.product.inventory.port

import org.springframework.http.client.support.HttpAccessor
import org.springframework.test.util.AopTestUtils
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.web.client.RestTemplate
import java.net.http.HttpClient
import java.time.Duration

fun connectTimeoutOf(httpAdapter: Any): Duration? {
    val adapter = AopTestUtils.getUltimateTargetObject<Any>(httpAdapter)
    val restTemplate = ReflectionTestUtils.getField(adapter, "restTemplate") as RestTemplate
    val requestFactory = ReflectionTestUtils.getField(restTemplate, HttpAccessor::class.java, "requestFactory")!!
    val httpClient = ReflectionTestUtils.getField(requestFactory, "httpClient") as HttpClient
    return httpClient.connectTimeout().orElse(null)
}
