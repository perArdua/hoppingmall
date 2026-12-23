package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.InventoryBucketLocker
import com.hoppingmall.product.inventory.domain.repository.InventoryBucketRepository
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.boot.test.context.runner.ApplicationContextRunner

@DisplayName("재고 모드 설정 값 검증")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class InventoryModeValidationTest {

    private val contextRunner = ApplicationContextRunner()
        .withBean(InventoryBucketRepository::class.java, { mock<InventoryBucketRepository>() })
        .withBean(InventoryBucketLocker::class.java, { mock<InventoryBucketLocker>() })
        .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
        .withUserConfiguration(BucketStockService::class.java)

    @Test
    fun bucket이_아닌_모드_값이면_기동이_실패한다() {
        listOf("buckets", "singel", "").forEach { mode ->
            contextRunner.withPropertyValues("inventory.mode=$mode").run { context ->
                assertThat(context).describedAs("inventory.mode=%s", mode).hasFailed()
                assertThat(context.startupFailure).rootCause().hasMessageContaining("inventory.mode")
            }
        }
    }

    @Test
    fun single이면_없어진_방식이라는_것과_할_일을_담아_기동이_실패한다() {
        listOf("single", "Single").forEach { mode ->
            contextRunner.withPropertyValues("inventory.mode=$mode").run { context ->
                assertThat(context).describedAs("inventory.mode=%s", mode).hasFailed()
                assertThat(context.startupFailure).rootCause()
                    .hasMessageContaining("inventory.mode")
                    .hasMessageContaining("'$mode'")
                    .hasMessageContaining("이 설정을 지우거나 bucket으로 바꾼다")
                    .hasMessageContaining(InventoryModeGuard.PROCEDURE)
            }
        }
    }

    @Test
    fun 모드_설정이_없거나_bucket이면_대소문자와_상관없이_뜬다() {
        mapOf(
            "설정 없음" to contextRunner,
            "bucket" to contextRunner.withPropertyValues("inventory.mode=bucket"),
            "BUCKET" to contextRunner.withPropertyValues("inventory.mode=BUCKET")
        ).forEach { (mode, runner) ->
            runner.run { context ->
                assertThat(context).describedAs("inventory.mode=%s", mode).hasNotFailed()
                assertThat(context).describedAs("inventory.mode=%s", mode).hasSingleBean(BucketStockService::class.java)
            }
        }
    }
}
