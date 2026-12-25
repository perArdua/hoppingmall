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
import com.hoppingmall.user.domain.MembershipEventLog
import com.hoppingmall.user.domain.enums.MembershipEventType
import com.hoppingmall.user.domain.enums.MembershipGrade
import com.hoppingmall.user.domain.repository.MembershipEventLogRepository
import com.hoppingmall.user.domain.repository.MembershipRepository
import com.hoppingmall.user.service.MembershipCommandService
import com.hoppingmall.user.service.MembershipCommandServiceImpl
import com.hoppingmall.user.service.MembershipPendingRevertService
import com.hoppingmall.user.support.MySqlJpaTestSupport
import io.confluent.kafka.schemaregistry.testutil.MockSchemaRegistry
import io.confluent.kafka.serializers.KafkaAvroSerializer
import io.confluent.kafka.serializers.subject.TopicRecordNameStrategy
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@DisplayName("멤버십 더하기·되돌리기 도착 순서별 누적 금액 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(properties = ["spring.jpa.properties.hibernate.show_sql=false"])
@Import(
    JpaConfig::class,
    MembershipCommandServiceImpl::class,
    MembershipEventConsumer::class,
    MembershipPendingRevertService::class,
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

    @Autowired
    private lateinit var membershipEventLogRepository: MembershipEventLogRepository

    @Autowired
    private lateinit var membershipCommandService: MembershipCommandService

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val converter = AvroEventConverter(jacksonObjectMapper())

    @BeforeEach
    fun cleanMembershipTables() {
        MEMBERSHIP_TABLES.forEach { jdbcTemplate.update("DELETE FROM $it") }
    }

    @AfterEach
    fun dropSchemaRegistryScope() {
        MockSchemaRegistry.dropScope(SCHEMA_SCOPE)
    }

    @AfterEach
    fun leaveMembershipTablesEmpty() {
        cleanMembershipTables()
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

    @Test
    fun 먼저_온_되돌리기는_거듭_실패해도_금액을_한_번만_적어_두고_누적_금액과_처리_기록은_건드리지_않는다() {
        arrive(purchase(paymentId = 1L, amount = "150000"))
        val revert = refund(paymentId = 2L, refundId = 21L, amount = "60000")

        val thrown = catchThrowable { membershipEventConsumer.handleMembershipUpdateRequest(revert) }
        assertThat(arrive(revert)).isFalse()
        assertThat(exhaustDlqRetries(revert)).isFalse()

        assertThat(thrown)
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage("같은 결제의 멤버십 더하기 기록이 아직 없어 되돌릴 금액을 적어 두고 더하기를 기다림: paymentId=2")
        assertThat(pendingReverts()).containsExactly("membership-revert-refund-21|$USER_ID|2|1002|60000.00")
        assertThat(eventLogs()).containsExactly("membership-TXN_1|PURCHASE")
        assertMembership(totalSpent = "150000", grade = MembershipGrade.SILVER)
    }

    @Test
    fun 더하기가_오면_적어_둔_되돌리기를_함께_반영해_처리_기록을_남기고_적어_둔_것은_지운다() {
        val first = refund(paymentId = 1L, refundId = 11L, amount = "30000")
        val second = refund(paymentId = 1L, refundId = 12L, amount = "60000")
        val otherPayment = cancel(paymentId = 2L, amount = "80000")
        listOf(first, second, otherPayment).forEach { assertThat(arrive(it)).isFalse() }

        assertThat(arrive(purchase(paymentId = 1L, amount = "150000"))).isTrue()

        assertMembership(totalSpent = "60000", grade = MembershipGrade.BRONZE)
        assertThat(eventLogs()).containsExactly(
            "membership-revert-refund-11|REVERT",
            "membership-revert-refund-12|REVERT",
            "membership-TXN_1|PURCHASE"
        )
        assertThat(pendingReverts()).containsExactly("membership-revert-cancel-2|$USER_ID|2|1002|80000.00")
    }

    @Test
    fun 더하기와_함께_반영된_되돌리기는_DLQ가_다시_처리해도_한_번만_깎이고_재처리는_성공으로_끝난다() {
        val revert = refund(paymentId = 1L, refundId = 11L, amount = "60000")
        assertThat(arrive(revert)).isFalse()
        arrive(purchase(paymentId = 1L, amount = "150000"))

        assertThat(retryFromDlq(revert)).isTrue()
        assertThat(arrive(revert)).isTrue()

        assertMembership(totalSpent = "90000", grade = MembershipGrade.BRONZE)
        assertThat(eventLogs()).containsExactly("membership-revert-refund-11|REVERT", "membership-TXN_1|PURCHASE")
        assertThat(pendingReverts()).isEmpty()
    }

    @Test
    fun DLQ_재처리가_더하기_앞에서_실패하고_뒤에서_다시_돌아도_되돌리기는_한_번만_깎인다() {
        val revert = refund(paymentId = 1L, refundId = 11L, amount = "60000")
        assertThat(arrive(revert)).isFalse()
        assertThat(retryFromDlq(revert)).isFalse()

        arrive(purchase(paymentId = 1L, amount = "150000"))
        assertMembership(totalSpent = "90000", grade = MembershipGrade.BRONZE)

        assertThat(retryFromDlq(revert)).isTrue()
        assertThat(retryFromDlq(revert)).isTrue()

        assertMembership(totalSpent = "90000", grade = MembershipGrade.BRONZE)
        assertThat(eventLogs()).containsExactly("membership-revert-refund-11|REVERT", "membership-TXN_1|PURCHASE")
        assertThat(pendingReverts()).isEmpty()
    }

    @Test
    fun 적어_둔_것_없이_실패했던_되돌리기는_더하기가_처리된_뒤의_재처리에서_전처럼_깎인다() {
        val revert = refund(paymentId = 1L, refundId = 11L, amount = "60000")
        arrive(purchase(paymentId = 1L, amount = "150000"))
        assertMembership(totalSpent = "150000", grade = MembershipGrade.SILVER)

        assertThat(retryFromDlq(revert)).isTrue()

        assertMembership(totalSpent = "90000", grade = MembershipGrade.BRONZE)
        assertThat(eventLogs()).containsExactly("membership-TXN_1|PURCHASE", "membership-revert-refund-11|REVERT")
        assertThat(pendingReverts()).isEmpty()
    }

    @Test
    fun 같은_되돌리기를_두_쪽이_동시에_적으려_하면_유일_키로_하나만_남고_늦은_쪽은_예외로_끝난다() {
        val revert = refund(paymentId = 1L, refundId = 11L, amount = "60000")
        val purchase = purchase(paymentId = 1L, amount = "150000")
        val recorded = CountDownLatch(1)
        val commitFirst = CountDownLatch(1)
        val first = executor.submit<Unit> {
            TransactionTemplate(transactionManager).executeWithoutResult {
                insertPendingRevert(eventId = "membership-revert-refund-11", paymentId = 1L, amount = "60000")
                recorded.countDown()
                assertThat(commitFirst.await(30, TimeUnit.SECONDS)).isTrue()
            }
        }
        assertThat(recorded.await(15, TimeUnit.SECONDS)).isTrue()

        val second = executor.submit<Throwable?> {
            catchThrowable { membershipEventConsumer.handleMembershipUpdateRequest(revert) }
        }
        awaitLockWaitOrCompletion(second, "늦은 쪽의 기록", "membership_pending_reverts")
        commitFirst.countDown()
        first.get(30, TimeUnit.SECONDS)

        assertThat(second.get(30, TimeUnit.SECONDS)).isInstanceOf(DataIntegrityViolationException::class.java)
        assertThat(pendingReverts()).containsExactly("membership-revert-refund-11|$USER_ID|1|1001|60000.00")
        assertThat(eventLogs()).isEmpty()

        assertThat(arrive(revert)).isFalse()
        assertThat(pendingReverts()).hasSize(1)
        assertThat(arrive(purchase)).isTrue()
        assertMembership(totalSpent = "90000", grade = MembershipGrade.BRONZE)
    }

    @Test
    fun 이전_누적_금액이_있을_때_더하기보다_큰_되돌리기가_먼저_와도_순서대로_온_것과_같이_0에서_멈춘다() {
        arrive(purchase(paymentId = 1L, amount = "30000"))
        val cancel = cancel(paymentId = 2L, amount = "50000")

        assertThat(arrive(cancel)).isFalse()
        arrive(purchase(paymentId = 2L, amount = "10000"))

        assertMembership(totalSpent = "0", grade = MembershipGrade.BRONZE)
    }

    @Test
    fun 금액이_0_이하인_되돌리기는_적어_두지_않고_비재시도_예외로_끝난다() {
        val revert = refund(paymentId = 1L, refundId = 11L, amount = "0")

        val thrown = catchThrowable { membershipEventConsumer.handleMembershipUpdateRequest(revert) }

        assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java).hasMessage("되돌릴 금액은 0보다 커야 합니다")
        assertThat(pendingReverts()).isEmpty()

        assertThat(arrive(purchase(paymentId = 1L, amount = "150000"))).isTrue()
        assertMembership(totalSpent = "150000", grade = MembershipGrade.SILVER)
    }

    @Test
    fun 이미_반영된_되돌리기를_적어_둔_것이_남아_있어도_더하기는_막히지_않고_두_번_빼지_않는다() {
        arrive(purchase(paymentId = 1L, amount = "150000"))
        insertPendingRevert(eventId = "membership-revert-refund-21", paymentId = 2L, amount = "60000")
        membershipEventLogRepository.save(
            MembershipEventLog(
                eventId = "membership-revert-refund-21", paymentId = 2L, orderId = 1002L, type = MembershipEventType.REVERT
            )
        )

        assertThat(arrive(purchase(paymentId = 2L, amount = "80000"))).isTrue()

        assertMembership(totalSpent = "230000", grade = MembershipGrade.SILVER)
        assertThat(pendingReverts()).isEmpty()
    }

    @Test
    fun 적어_둔_것을_모르는_옛_방식으로_더하기가_처리된_뒤에는_되돌리기_재처리가_빼면서_적어_둔_것을_지운다() {
        val revert = refund(paymentId = 1L, refundId = 11L, amount = "60000")
        assertThat(arrive(revert)).isFalse()
        addPurchaseWithoutPendingReverts(paymentId = 1L, amount = "150000")
        assertMembership(totalSpent = "150000", grade = MembershipGrade.SILVER)

        assertThat(retryFromDlq(revert)).isTrue()

        assertMembership(totalSpent = "90000", grade = MembershipGrade.BRONZE)
        assertThat(eventLogs()).containsExactly("membership-TXN_1|PURCHASE", "membership-revert-refund-11|REVERT")
        assertThat(pendingReverts()).isEmpty()
    }

    @Test
    fun 적어_둔_것을_모르는_옛_방식으로_더하기가_처리되고_되돌리기_재처리도_끝났으면_누적_금액은_높게_남고_적어_둔_것이_남는다() {
        val revert = refund(paymentId = 1L, refundId = 11L, amount = "60000")
        assertThat(arrive(revert)).isFalse()
        assertThat(exhaustDlqRetries(revert)).isFalse()

        addPurchaseWithoutPendingReverts(paymentId = 1L, amount = "150000")

        assertMembership(totalSpent = "150000", grade = MembershipGrade.SILVER)
        assertThat(pendingReverts()).containsExactly("membership-revert-refund-11|$USER_ID|1|1001|60000.00")
    }

    @Test
    fun 되돌리기는_멤버십_잠금을_얻은_뒤에_더하기_기록을_읽어_먼저_커밋된_더하기를_놓치지_않는다() {
        membershipCommandService.createMembership(USER_ID)
        val revert = refund(paymentId = 1L, refundId = 11L, amount = "60000")
        val commitPurchase = CountDownLatch(1)
        val purchaseTransaction = holdMembershipLockUntil(commitPurchase) {
            jdbcTemplate.update("UPDATE memberships SET total_spent = 150000, grade = 'SILVER' WHERE user_id = ?", USER_ID)
            jdbcTemplate.update(
                "INSERT INTO membership_event_logs (event_id, payment_id, order_id, type, created_at) " +
                    "VALUES ('membership-TXN_1', 1, 1001, 'PURCHASE', NOW(6))"
            )
        }

        val reverting = executor.submit<Boolean> {
            runCatching { membershipEventConsumer.handleMembershipUpdateRequest(revert) }.isSuccess
        }
        awaitLockWaitOrCompletion(reverting, "되돌리기", "memberships")
        commitPurchase.countDown()
        purchaseTransaction.get(30, TimeUnit.SECONDS)

        assertThat(reverting.get(30, TimeUnit.SECONDS)).isTrue()
        assertMembership(totalSpent = "90000", grade = MembershipGrade.BRONZE)
        assertThat(pendingReverts()).isEmpty()
    }

    @Test
    fun 더하기는_멤버십_잠금을_얻은_뒤에_적어_둔_되돌리기를_읽어_먼저_커밋된_것을_놓치지_않는다() {
        membershipCommandService.createMembership(USER_ID)
        val purchase = purchase(paymentId = 1L, amount = "150000")
        val commitPendingRevert = CountDownLatch(1)
        val pendingRevertTransaction = holdMembershipLockUntil(commitPendingRevert) {
            insertPendingRevert(eventId = "membership-revert-refund-11", paymentId = 1L, amount = "60000")
        }

        val adding = executor.submit<Boolean> { arrive(purchase) }
        awaitLockWaitOrCompletion(adding, "더하기", "memberships")
        commitPendingRevert.countDown()
        pendingRevertTransaction.get(30, TimeUnit.SECONDS)

        assertThat(adding.get(30, TimeUnit.SECONDS)).isTrue()
        assertMembership(totalSpent = "90000", grade = MembershipGrade.BRONZE)
        assertThat(pendingReverts()).isEmpty()
    }

    @Test
    fun 멤버십이_없는_회원에게_되돌리기와_더하기가_동시에_와도_되돌린_만큼_깎이고_적어_둔_것이_남지_않는다() {
        val revert = refund(paymentId = 1L, refundId = 11L, amount = "60000")
        val purchase = purchase(paymentId = 1L, amount = "150000")

        repeat(CONCURRENT_ROUNDS) {
            cleanMembershipTables()
            val start = CountDownLatch(1)
            val reverting = executor.submit<Boolean> {
                start.await()
                runCatching { membershipEventConsumer.handleMembershipUpdateRequest(revert) }.isSuccess
            }
            val adding = executor.submit<Boolean> {
                start.await()
                arrive(purchase)
            }
            start.countDown()

            val reverted = reverting.get(30, TimeUnit.SECONDS)
            assertThat(adding.get(30, TimeUnit.SECONDS)).isTrue()
            if (!reverted) assertThat(retryFromDlq(revert)).isTrue()

            assertMembership(totalSpent = "90000", grade = MembershipGrade.BRONZE)
            assertThat(pendingReverts()).isEmpty()
        }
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

    private fun holdMembershipLockUntil(commit: CountDownLatch, changeBeforeCommit: () -> Unit): Future<*> {
        val locked = CountDownLatch(1)
        val transaction = executor.submit<Unit> {
            TransactionTemplate(transactionManager).executeWithoutResult {
                jdbcTemplate.queryForList("SELECT id FROM memberships WHERE user_id = ? FOR UPDATE", USER_ID)
                locked.countDown()
                assertThat(commit.await(30, TimeUnit.SECONDS)).isTrue()
                changeBeforeCommit()
            }
        }
        assertThat(locked.await(15, TimeUnit.SECONDS)).isTrue()
        return transaction
    }

    private fun addPurchaseWithoutPendingReverts(paymentId: Long, amount: String) {
        TransactionTemplate(transactionManager).executeWithoutResult {
            membershipCommandService.addPurchaseAmount(USER_ID, BigDecimal(amount))
            membershipEventLogRepository.save(
                MembershipEventLog(
                    eventId = "membership-TXN_$paymentId", paymentId = paymentId, orderId = paymentId + ORDER_ID_OFFSET
                )
            )
        }
    }

    private fun insertPendingRevert(eventId: String, paymentId: Long, amount: String) {
        jdbcTemplate.update(
            "INSERT INTO membership_pending_reverts (event_id, user_id, payment_id, order_id, amount, created_at) " +
                "VALUES (?, ?, ?, ?, ?, NOW(6))",
            eventId, USER_ID, paymentId, paymentId + ORDER_ID_OFFSET, BigDecimal(amount)
        )
    }

    private fun pendingReverts(): List<String> =
        jdbcTemplate.queryForList(
            "SELECT CONCAT_WS('|', event_id, user_id, payment_id, order_id, amount) FROM membership_pending_reverts ORDER BY id",
            String::class.java
        )

    private fun eventLogs(): List<String> =
        jdbcTemplate.queryForList(
            "SELECT CONCAT_WS('|', event_id, type) FROM membership_event_logs ORDER BY id",
            String::class.java
        )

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

    private fun roundTrip(eventType: String, eventData: Map<String, Any?>): String =
        ROUND_TRIPPED.getOrPut(eventType to eventData) { serializeAndDeserialize(eventType, eventData) }

    private fun serializeAndDeserialize(eventType: String, eventData: Map<String, Any?>): String {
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
        private const val CONCURRENT_ROUNDS = 20
        private val ROUND_TRIPPED = ConcurrentHashMap<Pair<String, Map<String, Any?>>, String>()
        private val MEMBERSHIP_TABLES = listOf("membership_pending_reverts", "membership_event_logs", "memberships")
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
