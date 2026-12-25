package com.hoppingmall.user.consumer

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.common.event.AvroEventConverter
import com.hoppingmall.common.event.AvroJsonDeserializer
import com.hoppingmall.common.event.KafkaEventMapper
import com.hoppingmall.dlq.reprocess.DLQReprocessors
import com.hoppingmall.dlq.service.DLQCommandService
import com.hoppingmall.user.config.JpaConfig
import com.hoppingmall.user.domain.enums.MembershipGrade
import com.hoppingmall.user.domain.repository.MembershipRepository
import com.hoppingmall.user.service.MembershipCommandServiceImpl
import com.hoppingmall.user.support.MySqlJpaTestSupport
import io.confluent.kafka.schemaregistry.testutil.MockSchemaRegistry
import io.confluent.kafka.serializers.KafkaAvroSerializer
import io.confluent.kafka.serializers.subject.TopicRecordNameStrategy
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import

@DisplayName("멤버십 더하기·되돌리기 도착 순서별 누적 금액 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@DataJpaTest(showSql = false, properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@Import(
    JpaConfig::class,
    MembershipCommandServiceImpl::class,
    MembershipEventConsumer::class,
    MembershipDLQReprocessor::class,
    DLQReprocessors::class,
    MembershipArrivalOrderMySqlIntegrationTest.TestConfig::class
)
class MembershipArrivalOrderMySqlIntegrationTest : MySqlJpaTestSupport() {

    @TestConfiguration
    class TestConfig {
        @Bean
        fun kafkaEventMapper(): KafkaEventMapper =
            KafkaEventMapper(ObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE))
    }

    @Autowired
    private lateinit var membershipEventConsumer: MembershipEventConsumer

    @Autowired
    private lateinit var dlqReprocessors: DLQReprocessors

    @Autowired
    private lateinit var membershipRepository: MembershipRepository

    private val converter = AvroEventConverter(jacksonObjectMapper())

    @BeforeEach
    fun cleanMembershipTables() {
        MEMBERSHIP_TABLES.forEach { jdbcTemplate.update("DELETE FROM $it") }
    }

    @AfterEach
    fun dropSchemaRegistryScope() {
        MockSchemaRegistry.dropScope(SCHEMA_SCOPE)
    }

    @Test
    fun 더하기_뒤에_되돌리기가_오면_되돌린_만큼_깎인다() {
        arrive(purchase(paymentId = 1L, amount = "150000"))
        arrive(refund(paymentId = 1L, refundId = 11L, amount = "60000"))

        assertMembership(totalSpent = "90000", grade = MembershipGrade.BRONZE)
    }

    @Test
    fun 되돌리기가_먼저_와도_DLQ_재처리가_더하기_뒤에_돌면_되돌린_만큼_깎인다() {
        val revert = refund(paymentId = 1L, refundId = 11L, amount = "60000")

        assertThat(arrive(revert)).isFalse()
        arrive(purchase(paymentId = 1L, amount = "150000"))
        retryFromDlq(revert)

        assertMembership(totalSpent = "90000", grade = MembershipGrade.BRONZE)
    }

    @Test
    fun 되돌리기가_먼저_와서_DLQ_재처리를_다_쓴_뒤에_더하기가_와도_되돌린_만큼_깎인다() {
        val revert = refund(paymentId = 1L, refundId = 11L, amount = "60000")

        assertThat(arrive(revert)).isFalse()
        assertThat(exhaustDlqRetries(revert)).isFalse()
        arrive(purchase(paymentId = 1L, amount = "150000"))

        assertMembership(totalSpent = "90000", grade = MembershipGrade.BRONZE)
    }

    @Test
    fun 전액_취소가_먼저_와서_DLQ_재처리를_다_쓴_뒤에_더하기가_와도_등급이_오르지_않는다() {
        arrive(purchase(paymentId = 1L, amount = "50000"))
        val cancel = cancel(paymentId = 2L, amount = "60000")

        assertThat(arrive(cancel)).isFalse()
        assertThat(exhaustDlqRetries(cancel)).isFalse()
        arrive(purchase(paymentId = 2L, amount = "60000"))

        assertMembership(totalSpent = "50000", grade = MembershipGrade.BRONZE)
    }

    @Test
    fun 더하기보다_큰_되돌리기가_먼저_와도_순서대로_온_것과_같이_0에서_멈춘다() {
        val cancel = cancel(paymentId = 1L, amount = "50000")

        assertThat(arrive(cancel)).isFalse()
        assertThat(exhaustDlqRetries(cancel)).isFalse()
        arrive(purchase(paymentId = 1L, amount = "10000"))

        assertMembership(totalSpent = "0", grade = MembershipGrade.BRONZE)
    }

    @Test
    fun 더하기가_끝내_오지_않는_되돌리기는_누적_금액과_등급을_바꾸지_않는다() {
        arrive(purchase(paymentId = 1L, amount = "150000"))
        val revert = refund(paymentId = 2L, refundId = 21L, amount = "60000")

        assertThat(arrive(revert)).isFalse()
        assertThat(exhaustDlqRetries(revert)).isFalse()
        assertThat(arrive(revert)).isFalse()

        assertMembership(totalSpent = "150000", grade = MembershipGrade.SILVER)
    }

    @Test
    fun 멤버십이_없는_회원에게_더하기가_끝내_오지_않는_되돌리기만_오면_멤버십을_만들지_않는다() {
        val revert = refund(paymentId = 2L, refundId = 21L, amount = "60000")

        assertThat(arrive(revert)).isFalse()
        assertThat(exhaustDlqRetries(revert)).isFalse()

        assertThat(membershipRepository.findByUserId(USER_ID)).isNull()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("arrivalOrders")
    fun 두_결제의_더하기와_되돌리기가_어떤_순서로_오고_실패한_것이_DLQ_재처리를_다_써도_끝_값이_같다(order: String) {
        val messages = twoPaymentMessages()

        order.split(ARRIVAL_SEPARATOR).forEach { name ->
            val message = messages.getValue(name)
            if (!arrive(message)) exhaustDlqRetries(message)
        }

        assertMembership(totalSpent = "60000", grade = MembershipGrade.BRONZE)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("singlePaymentArrivalOrders")
    fun 한_결제의_더하기와_부분_되돌리기가_어떤_순서로_와도_실패한_것을_DLQ가_마지막에_재처리하면_끝_값이_같다(order: String) {
        val messages = twoPaymentMessages()

        val failed = order.split(ARRIVAL_SEPARATOR).map { messages.getValue(it) }.filterNot { arrive(it) }
        failed.forEach { retryFromDlq(it) }

        assertMembership(totalSpent = "60000", grade = MembershipGrade.BRONZE)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("singlePaymentArrivalOrders")
    fun 한_결제의_더하기와_부분_되돌리기가_어떤_순서로_두_번씩_이어서_와도_끝_값이_같다(order: String) {
        val messages = twoPaymentMessages()

        order.split(ARRIVAL_SEPARATOR).map { messages.getValue(it) }.forEach { message ->
            repeat(2) {
                if (!arrive(message)) exhaustDlqRetries(message)
            }
        }

        assertMembership(totalSpent = "60000", grade = MembershipGrade.BRONZE)
    }

    private fun twoPaymentMessages(): Map<String, String> = mapOf(
        "더하기1" to purchase(paymentId = 1L, amount = "150000"),
        "환불1a" to refund(paymentId = 1L, refundId = 11L, amount = "30000"),
        "환불1b" to refund(paymentId = 1L, refundId = 12L, amount = "60000"),
        "더하기2" to purchase(paymentId = 2L, amount = "80000"),
        "취소2" to cancel(paymentId = 2L, amount = "80000")
    )

    private fun arrive(message: String): Boolean {
        repeat(LISTENER_ATTEMPTS) {
            if (runCatching { membershipEventConsumer.handleMembershipUpdateRequest(message) }.isSuccess) return true
        }
        return false
    }

    private fun retryFromDlq(message: String): Boolean =
        runCatching {
            dlqReprocessors.reprocess(
                KafkaTopics.MEMBERSHIP_UPDATE_REQUEST, MembershipEventConsumer.CONSUMER_GROUP, USER_ID.toString(), message
            )
        }.isSuccess

    private fun exhaustDlqRetries(message: String): Boolean {
        repeat(DLQCommandService.MAX_RETRY_COUNT) {
            if (retryFromDlq(message)) return true
        }
        return false
    }

    private fun assertMembership(totalSpent: String, grade: MembershipGrade) {
        val membership = membershipRepository.findByUserId(USER_ID)!!
        assertThat(membership.totalSpent).isEqualByComparingTo(totalSpent)
        assertThat(membership.grade).isEqualTo(grade)
    }

    private fun purchase(paymentId: Long, amount: String): String = roundTrip(
        "MembershipUpdateRequested",
        mapOf(
            "eventId" to "membership-TXN_$paymentId",
            "userId" to USER_ID,
            "orderId" to paymentId + ORDER_ID_OFFSET,
            "paymentId" to paymentId,
            "amount" to amount
        )
    )

    private fun cancel(paymentId: Long, amount: String): String = roundTrip(
        "MembershipRevertRequested",
        mapOf(
            "eventId" to "membership-revert-cancel-$paymentId",
            "userId" to USER_ID,
            "orderId" to paymentId + ORDER_ID_OFFSET,
            "paymentId" to paymentId,
            "amount" to amount,
            "reason" to "CANCEL",
            "refundId" to null
        )
    )

    private fun refund(paymentId: Long, refundId: Long, amount: String): String = roundTrip(
        "MembershipRevertRequested",
        mapOf(
            "eventId" to "membership-revert-refund-$refundId",
            "userId" to USER_ID,
            "orderId" to paymentId + ORDER_ID_OFFSET,
            "paymentId" to paymentId,
            "amount" to amount,
            "reason" to "REFUND",
            "refundId" to refundId
        )
    )

    private fun roundTrip(eventType: String, eventData: Map<String, Any?>): String {
        val config = mapOf(
            "schema.registry.url" to "mock://$SCHEMA_SCOPE",
            "value.subject.name.strategy" to TopicRecordNameStrategy::class.java.name
        )
        val serializer = KafkaAvroSerializer().apply { configure(config, false) }
        val deserializer = AvroJsonDeserializer().apply { configure(config, false) }
        val topic = KafkaTopics.MEMBERSHIP_UPDATE_REQUEST
        val record = converter.convertJsonToAvro(eventType, jacksonObjectMapper().writeValueAsString(eventData))
        return deserializer.deserialize(topic, serializer.serialize(topic, record))!!
    }

    companion object {
        private const val SCHEMA_SCOPE = "membership-arrival-order"
        private const val ARRIVAL_SEPARATOR = " → "
        private const val LISTENER_ATTEMPTS = 4
        private const val USER_ID = 37L
        private const val ORDER_ID_OFFSET = 1000L
        private val MEMBERSHIP_TABLES = listOf("membership_event_logs", "memberships")
        private val SINGLE_PAYMENT_MESSAGE_NAMES = listOf("더하기1", "환불1a", "환불1b")
        private val MESSAGE_NAMES = SINGLE_PAYMENT_MESSAGE_NAMES + listOf("더하기2", "취소2")

        @JvmStatic
        fun arrivalOrders(): List<String> = permutations(MESSAGE_NAMES).map { it.joinToString(ARRIVAL_SEPARATOR) }

        @JvmStatic
        fun singlePaymentArrivalOrders(): List<String> =
            permutations(SINGLE_PAYMENT_MESSAGE_NAMES).map { it.joinToString(ARRIVAL_SEPARATOR) }

        private fun permutations(names: List<String>): List<List<String>> =
            if (names.size <= 1) listOf(names)
            else names.flatMap { head -> permutations(names - head).map { listOf(head) + it } }
    }
}
