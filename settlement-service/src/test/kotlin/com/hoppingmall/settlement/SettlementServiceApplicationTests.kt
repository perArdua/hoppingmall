package com.hoppingmall.settlement

import com.hoppingmall.settlement.support.MySqlApplicationTestSupport
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles

@SpringBootTest
@ActiveProfiles("test")
class SettlementServiceApplicationTests : MySqlApplicationTestSupport() {

    @Test
    fun contextLoads() {
    }
}
