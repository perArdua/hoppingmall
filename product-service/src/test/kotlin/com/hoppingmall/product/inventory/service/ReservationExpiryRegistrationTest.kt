package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.InventoryBucketLocker
import com.hoppingmall.product.inventory.domain.repository.InventoryBucketRepository
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.transaction.PlatformTransactionManager

@DisplayName("예약 만료 처리기 조건부 등록")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ReservationExpiryRegistrationTest {

    private val handlerRunner = ApplicationContextRunner()
        .withBean(InventoryReservationRepository::class.java, { mock<InventoryReservationRepository>() })
        .withBean(InventoryRepository::class.java, { mock<InventoryRepository>() })
        .withBean(InventoryBucketRepository::class.java, { mock<InventoryBucketRepository>() })
        .withBean(InventoryBucketLocker::class.java, { mock<InventoryBucketLocker>() })
        .withBean(ReservationLinkPort::class.java, { mock<ReservationLinkPort>() })
        .withBean(PlatformTransactionManager::class.java, { mock<PlatformTransactionManager>() })
        .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
        .withUserConfiguration(
            BucketStockService::class.java,
            ReservationExpiryScheduler::class.java,
            ReservationLinkCheckJob::class.java
        )

    @Test
    fun 모드_설정이_없거나_single이면_대소문자와_상관없이_기존_만료_스케줄러_하나만_등록되고_링크_확인_잡은_등록되지_않는다() {
        mapOf(
            "설정 없음" to handlerRunner,
            "single" to handlerRunner.withPropertyValues("inventory.mode=single"),
            "Single" to handlerRunner.withPropertyValues("inventory.mode=Single")
        ).forEach { (mode, runner) ->
            runner.run { context ->
                assertThat(context).describedAs("inventory.mode=%s", mode).hasNotFailed()
                assertThat(context).describedAs("inventory.mode=%s", mode).hasSingleBean(ReservationExpiryScheduler::class.java)
                assertThat(context).describedAs("inventory.mode=%s", mode).doesNotHaveBean(ReservationLinkCheckJob::class.java)
            }
        }
    }

    @Test
    fun bucket_모드면_대소문자와_상관없이_링크_확인_잡_하나만_등록되고_기존_만료_스케줄러는_등록되지_않는다() {
        listOf("bucket", "BUCKET").forEach { mode ->
            handlerRunner.withPropertyValues("inventory.mode=$mode").run { context ->
                assertThat(context).describedAs("inventory.mode=%s", mode).hasNotFailed()
                assertThat(context).describedAs("inventory.mode=%s", mode).hasSingleBean(ReservationLinkCheckJob::class.java)
                assertThat(context).describedAs("inventory.mode=%s", mode).doesNotHaveBean(ReservationExpiryScheduler::class.java)
            }
        }
    }
}
