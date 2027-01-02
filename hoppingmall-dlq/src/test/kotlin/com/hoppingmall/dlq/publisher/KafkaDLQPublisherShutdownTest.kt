package com.hoppingmall.dlq.publisher

import com.hoppingmall.common.shutdown.ShutdownBudget
import org.apache.kafka.clients.CommonClientConfigs
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.springframework.kafka.core.DefaultKafkaConsumerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.test.util.ReflectionTestUtils

@DisplayName("DLQ 재발행 프로듀서의 종료")
@DisplayNameGeneration(ReplaceUnderscores::class)
class KafkaDLQPublisherShutdownTest {

    @Test
    fun 소비자_설정으로_만든_프로듀서도_정한_시간까지만_닫히기를_기다린다() {
        val consumerFactory = DefaultKafkaConsumerFactory<String, Any>(
            mapOf(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG to "localhost:9092")
        )

        val publisher = KafkaDLQPublisherAutoConfiguration().consumerAlignedKafkaDLQMessagePublisher(consumerFactory)

        val template = ReflectionTestUtils.getField(publisher, "kafkaTemplate") as KafkaTemplate<*, *>
        assertThat(template.producerFactory.physicalCloseTimeout).isEqualTo(ShutdownBudget.PRODUCER_CLOSE)
    }
}
