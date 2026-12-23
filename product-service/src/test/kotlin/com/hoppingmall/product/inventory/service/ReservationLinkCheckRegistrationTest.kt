package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.InventoryBucketLocker
import com.hoppingmall.product.inventory.domain.repository.InventoryBucketRepository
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

@DisplayName("예약 링크 확인 잡 조건부 등록")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ReservationLinkCheckRegistrationTest {

    @Test
    fun 모드_값이_대문자여도_실제_모드_판정을_거쳐_링크_확인_잡이_등록된다() {
        ApplicationContextRunner()
            .withBean(InventoryReservationRepository::class.java, { mock<InventoryReservationRepository>() })
            .withBean(InventoryBucketRepository::class.java, { mock<InventoryBucketRepository>() })
            .withBean(InventoryBucketLocker::class.java, { mock<InventoryBucketLocker>() })
            .withBean(ReservationLinkPort::class.java, { mock<ReservationLinkPort>() })
            .withBean(PlatformTransactionManager::class.java, { mock<PlatformTransactionManager>() })
            .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
            .withUserConfiguration(BucketStockService::class.java, ReservationLinkCheckJob::class.java)
            .withPropertyValues("inventory.mode=BUCKET")
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context.getBean(BucketStockService::class.java).enabled).isTrue()
                assertThat(context).hasSingleBean(ReservationLinkCheckJob::class.java)
            }
    }
}
