package com.hoppingmall.common.page

import com.hoppingmall.common.GlobalExceptionHandler
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.data.web.SpringDataWebAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import org.springframework.data.domain.Sort
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
class CreationOrderSortTestController {
    @GetMapping("/creation-order")
    fun list(@RequestParam(defaultValue = "0") page: Int, sort: Sort): String =
        CreationOrderSort.pageRequest(page, 10, sort).sort.toString()
}

@DisplayName("생성 순서 목록 정렬")
@DisplayNameGeneration(ReplaceUnderscores::class)
class CreationOrderSortTest {

    @Test
    fun 정렬이_없으면_id_내림차순이다() {
        assertThat(CreationOrderSort.resolve(Sort.unsorted())).isEqualTo(Sort.by(Sort.Direction.DESC, "id"))
    }

    @ParameterizedTest
    @CsvSource("createdAt,ASC", "createdAt,DESC", "id,ASC", "id,DESC")
    fun 허용한_속성은_방향만_살려_id_정렬로_바꾼다(property: String, direction: Sort.Direction) {
        assertThat(CreationOrderSort.resolve(Sort.by(direction, property))).isEqualTo(Sort.by(direction, "id"))
    }

    @Test
    fun 여러_속성이면_첫_속성의_방향을_따른다() {
        val sort = Sort.by(Sort.Order.asc("createdAt"), Sort.Order.desc("id"))

        assertThat(CreationOrderSort.resolve(sort)).isEqualTo(Sort.by(Sort.Direction.ASC, "id"))
    }

    @Test
    fun 허용하지_않은_속성이_하나라도_있으면_sort_필드_오류다() {
        assertThatThrownBy { CreationOrderSort.resolve(Sort.by(Sort.Order.desc("createdAt"), Sort.Order.asc("amount"))) }
            .isInstanceOfSatisfying(RequestRangeException::class.java) {
                assertThat(it.errors.map { error -> error.field }).containsExactly(CreationOrderSort.SORT)
            }
    }

    @Test
    fun 스프링_자동_설정의_sort_인자가_요청의_정렬을_그대로_넘기고_틀린_속성은_400_C001이다() {
        WebApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    JacksonAutoConfiguration::class.java,
                    HttpMessageConvertersAutoConfiguration::class.java,
                    WebMvcAutoConfiguration::class.java,
                    SpringDataWebAutoConfiguration::class.java
                )
            )
            .withUserConfiguration(GlobalExceptionHandler::class.java, CreationOrderSortTestController::class.java)
            .run { context ->
                val mockMvc = MockMvcBuilders.webAppContextSetup(context).build()

                mockMvc.get("/creation-order").andExpect { content { string("id: DESC") } }
                mockMvc.get("/creation-order") { param("sort", "createdAt,asc") }
                    .andExpect { content { string("id: ASC") } }
                mockMvc.get("/creation-order") { param("sort", "amount,desc") }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("C001") }
                    jsonPath("$.errors[0].field") { value("sort") }
                }
            }
    }
}
