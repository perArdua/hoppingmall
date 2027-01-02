package com.hoppingmall.common

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import java.io.File

@DisplayName("서비스만 바뀐 CI 실행에서 모든 모듈의 코드를 읽는 테스트를 고르는 규칙")
@DisplayNameGeneration(ReplaceUnderscores::class)
class EveryModuleCheckTest {

    @Test
    fun 모듈_밖의_파일을_읽는_공통_테스트에는_every_module_태그가_있다() {
        val readingOutside = File("src/test").walk()
            .filter { it.extension == "kt" && PATH_OUTSIDE_MODULE.containsMatchIn(it.readText()) }
            .toList()

        assertThat(readingOutside.map { it.name }).contains("GrpcHandBuiltConnectionTest.kt")
        assertThat(readingOutside.filterNot { TAG.containsMatchIn(it.readText()) }.map { it.name }).isEmpty()
    }

    @Test
    fun everyModuleCheck는_그_태그만_고르고_고른_테스트가_없으면_실패한다() {
        val definition = File("build.gradle.kts").readText().substringAfter("tasks.register<Test>(\"everyModuleCheck\")", "")

        assertThat(definition).contains(
            "includeTags(\"every-module\")", "includeTestsMatching(\"*\")", "isFailOnNoMatchingTests = true"
        )
    }

    private companion object {
        val PATH_OUTSIDE_MODULE = Regex("\"\\.\\.[/\"]|parent[F]ile|user[.]dir|toAbsolute[P]ath")
        val TAG = Regex("^@Tag\\(\"every-module\"\\)", RegexOption.MULTILINE)
    }
}
