package com.hoppingmall.user.config.ratelimit

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.ApiResponse
import com.hoppingmall.common.CommonErrorCode
import com.hoppingmall.common.UserPrincipal
import io.github.bucket4j.Bandwidth
import io.github.bucket4j.BucketConfiguration
import io.github.bucket4j.distributed.proxy.ProxyManager
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.util.AntPathMatcher
import org.springframework.web.servlet.HandlerInterceptor

class RateLimitInterceptor(
    private val proxyManager: ProxyManager<String>,
    private val trustedProxyCount: Int = 0
) : HandlerInterceptor {

    private val clientIpResolver = ClientIpResolver(trustedProxyCount)

    private val pathMatcher = AntPathMatcher()

    private val objectMapper = ObjectMapper()

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val policy = findMatchingPolicy(request) ?: return true

        val key = resolveKey(policy, request) ?: return true
        val bucketKey = "${policy.pathPattern}:${policy.httpMethod}:$key"

        val bucket = proxyManager.builder()
            .build(bucketKey) { buildConfiguration(policy) }

        val probe = bucket.tryConsumeAndReturnRemaining(1)
        if (!probe.isConsumed) {
            response.status = HttpStatus.TOO_MANY_REQUESTS.value()
            response.contentType = MediaType.APPLICATION_JSON_VALUE
            response.characterEncoding = "UTF-8"
            val retryAfterSeconds = probe.nanosToWaitForRefill / 1_000_000_000 + 1
            response.setHeader("Retry-After", retryAfterSeconds.toString())
            response.writer.write(objectMapper.writeValueAsString(ApiResponse.failure<Unit>(CommonErrorCode.TOO_MANY_REQUESTS)))
            return false
        }

        return true
    }

    private fun findMatchingPolicy(request: HttpServletRequest): RateLimitPolicy? {
        val requestPath = request.requestURI
        val requestMethod = request.method
        return RateLimitPolicy.POLICIES.find { policy ->
            policy.httpMethod.equals(requestMethod, ignoreCase = true)
                    && pathMatcher.match(policy.pathPattern, requestPath)
        }
    }

    private fun resolveKey(policy: RateLimitPolicy, request: HttpServletRequest): String? {
        return when (policy.keyType) {
            RateLimitKeyType.IP -> clientIpResolver.resolve(request)
            RateLimitKeyType.USER_ID -> {
                val auth = SecurityContextHolder.getContext().authentication ?: return null
                val principal = auth.principal as? UserPrincipal ?: return null
                principal.getUserId().toString()
            }
        }
    }

    private fun buildConfiguration(policy: RateLimitPolicy): BucketConfiguration {
        return BucketConfiguration.builder()
            .addLimit(
                Bandwidth.builder()
                    .capacity(policy.capacity)
                    .refillGreedy(policy.refillTokens, policy.refillDuration)
                    .build()
            )
            .build()
    }
}
