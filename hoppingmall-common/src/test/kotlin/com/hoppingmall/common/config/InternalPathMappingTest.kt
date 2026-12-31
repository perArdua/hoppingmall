package com.hoppingmall.common.config

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File

@DisplayName("모든 모듈의 내부 HTTP 경로")
@DisplayNameGeneration(ReplaceUnderscores::class)
@Tag("every-module")
class InternalPathMappingTest {

    private val root = File("..")
    private val sources = checkNotNull(root.listFiles())
        .filter { it.name != "api-gateway" }
        .map { it.resolve("src/main") }
        .filter { it.isDirectory }

    @Test
    fun 내부_경로를_매핑하거나_열어_두는_서비스가_없다() {
        val mentioned = sources.flatMap { module ->
            module.walk().filter { it.isFile && it.extension in SOURCE_EXTENSIONS }.flatMap { file ->
                file.readLines().filter(INTERNAL_PATH::containsMatchIn)
                    .map { "${file.relativeTo(root).invariantSeparatorsPath}: ${it.trim()}" }
            }
        }

        assertThat(mentioned).containsExactly(NOTIFICATION_DENIES_ALL)
    }

    private companion object {
        val SOURCE_EXTENSIONS = setOf("kt", "java")
        val INTERNAL_PATH = Regex(""""/?internal[/"]""")
        const val NOTIFICATION_DENIES_ALL =
            "notification-service/src/main/kotlin/com/hoppingmall/notification/config/SecurityConfig.kt: " +
                """auth.requestMatchers("/internal/**").denyAll()"""
    }
}
