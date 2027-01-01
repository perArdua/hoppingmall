package com.hoppingmall.common.resilience

import io.github.resilience4j.bulkhead.annotation.Bulkhead
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import io.github.resilience4j.ratelimiter.annotation.RateLimiter
import io.github.resilience4j.retry.annotation.Retry
import io.github.resilience4j.spring6.fallback.FallbackMethod
import io.github.resilience4j.timelimiter.annotation.TimeLimiter
import org.assertj.core.api.Assertions.assertThat
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.annotation.AnnotationUtils
import org.springframework.core.type.classreading.MetadataReader
import org.springframework.objenesis.SpringObjenesis
import org.springframework.util.ClassUtils
import org.springframework.util.ReflectionUtils
import java.lang.reflect.Method
import java.lang.reflect.Modifier

object FallbackMethodCheck {

    private val ANNOTATIONS = listOf(
        CircuitBreaker::class.java, Retry::class.java, Bulkhead::class.java, RateLimiter::class.java, TimeLimiter::class.java
    )
    private val objenesis = SpringObjenesis()

    fun assertFallbacksOfMainClasses(application: Class<*>) {
        val fallbacks = mainClasses(application).flatMap(::fallbacksOf)

        assertThat(fallbacks).describedAs("${application.packageName} 아래에서 fallbackMethod를 지정한 메서드").isNotEmpty()
        assertThat(fallbacks.mapNotNull(::problemOf)).describedAs("쓸 수 없는 대체 메서드").isEmpty()
    }

    private fun mainClasses(application: Class<*>): List<Class<*>> {
        val scanner = object : ClassPathScanningCandidateComponentProvider(false) {
            override fun isCandidateComponent(metadataReader: MetadataReader): Boolean = true
        }
        return scanner.findCandidateComponents(application.packageName)
            .map { ClassUtils.forName(it.beanClassName!!, application.classLoader) }
            .filter { it.protectionDomain.codeSource.location == application.protectionDomain.codeSource.location }
    }

    private fun fallbacksOf(type: Class<*>): List<Fallback> =
        ReflectionUtils.getAllDeclaredMethods(type).filterNot { it.isBridge }.flatMap { method ->
            ANNOTATIONS
                .mapNotNull { method.getAnnotation(it)?.let(::fallbackName) ?: fallbackNameOfClass(method, it) }
                .filter { it.isNotEmpty() }
                .map { Fallback(type, method, it) }
        }

    private fun fallbackNameOfClass(method: Method, annotation: Class<out Annotation>): String? =
        method.declaringClass.getAnnotation(annotation)
            ?.let(::fallbackName)
            ?.takeIf { Modifier.isPublic(method.modifiers) && it != method.name }

    private fun fallbackName(annotation: Annotation): String =
        AnnotationUtils.getValue(annotation, "fallbackMethod") as String

    private fun problemOf(fallback: Fallback): String? {
        val target = objenesis.newInstance(fallback.type, false)
        val lookup = runCatching {
            FallbackMethod.create(fallback.name, fallback.method, arrayOfNulls(fallback.method.parameterCount), target, target)
        }
        return when {
            lookup.isFailure -> "$fallback: 라이브러리가 찾지 못함 (${lookup.exceptionOrNull()})"
            fallback.candidates().any { !isPublic(it) } -> "$fallback: 메서드나 클래스가 public이 아님"
            else -> null
        }
    }

    private fun isPublic(method: Method): Boolean =
        Modifier.isPublic(method.modifiers) && Modifier.isPublic(method.declaringClass.modifiers)

    private class Fallback(val type: Class<*>, val method: Method, val name: String) {

        fun candidates(): List<Method> = ReflectionUtils.getAllDeclaredMethods(type).filter {
            it.name == name && it.parameterCount > 0 && Throwable::class.java.isAssignableFrom(it.parameterTypes.last())
        }

        override fun toString(): String = "${type.name}.${method.name} -> $name"
    }
}
