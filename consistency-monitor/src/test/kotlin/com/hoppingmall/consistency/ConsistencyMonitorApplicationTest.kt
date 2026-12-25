package com.hoppingmall.consistency

import com.hoppingmall.consistency.auth.TestTokens
import com.hoppingmall.consistency.config.ConsistencyProperties
import com.hoppingmall.consistency.enums.Severity
import com.hoppingmall.consistency.invariant.InvariantCatalog
import com.hoppingmall.consistency.support.MySqlContainerSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Duration

@SpringBootTest(
    properties = [
        "consistency.initial-delay-ms=3600000",
        "consistency.full-sweep.initial-delay-ms=3600000",
        "jwt.secret=${TestTokens.SECRET}"
    ]
)
@DisplayName("consistency-monitor 컨텍스트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class ConsistencyMonitorApplicationTest {

    @Autowired
    private lateinit var properties: ConsistencyProperties

    @Autowired
    private lateinit var catalog: InvariantCatalog

    @Test
    fun 모든_점검_항목에_정책이_선언되어_있다() {
        assertThat(catalog.definitions).hasSize(16)
        assertThat(properties.policies.keys).containsExactlyInAnyOrderElementsOf(catalog.definitions.map { it.id })
        assertThat(properties.policyOf("INV-1R").severity).isEqualTo(Severity.CRITICAL)
        assertThat(properties.policyOf("INV-2b").graceSeconds).isEqualTo(Duration.ofSeconds(60))
        assertThat(properties.policyOf("INV-1").graceSeconds).isEqualTo(Duration.ofSeconds(60))
        assertThat(properties.sources.keys).containsExactlyInAnyOrder("order", "payment", "product", "user", "notification")
        assertThat(properties.recentWindowMinutes).isEqualTo(10)
        assertThat(properties.fullSweep.chunkSize).isEqualTo(5000)
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun mysqlProperties(registry: DynamicPropertyRegistry) {
            MySqlContainerSupport.register(registry, "consistency_context")
        }
    }
}
