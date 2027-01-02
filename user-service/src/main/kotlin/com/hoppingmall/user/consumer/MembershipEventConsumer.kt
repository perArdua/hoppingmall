package com.hoppingmall.user.consumer

import com.fasterxml.jackson.databind.JsonNode
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.common.consumer.executeIdempotently
import com.hoppingmall.common.event.KafkaEventMapper
import com.hoppingmall.user.domain.MembershipEventLog
import com.hoppingmall.user.domain.enums.MembershipEventType
import com.hoppingmall.user.domain.repository.MembershipEventLogRepository
import com.hoppingmall.user.domain.repository.MembershipPendingRevertRepository
import com.hoppingmall.user.service.MembershipCommandService
import com.hoppingmall.user.service.MembershipPendingRevertService
import org.slf4j.LoggerFactory
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
@Transactional
class MembershipEventConsumer(
    private val membershipCommandService: MembershipCommandService,
    private val membershipEventLogRepository: MembershipEventLogRepository,
    private val membershipPendingRevertRepository: MembershipPendingRevertRepository,
    private val membershipPendingRevertService: MembershipPendingRevertService,
    private val kafkaEventMapper: KafkaEventMapper
) {

    companion object {
        const val CONSUMER_GROUP = "membership-service"
        private const val REVERT_EVENT_TYPE = "MembershipRevertRequested"
    }

    private val log = LoggerFactory.getLogger(javaClass)

    @KafkaListener(topics = [KafkaTopics.MEMBERSHIP_UPDATE_REQUEST], groupId = CONSUMER_GROUP)
    fun handleMembershipUpdateRequest(message: String) {
        val node = kafkaEventMapper.readValue(message, JsonNode::class.java)
        if (node.get("eventType")?.asText() == REVERT_EVENT_TYPE) {
            revert(kafkaEventMapper.treeToValue(node, MembershipRevertRequestEvent::class.java))
            return
        }
        val event = kafkaEventMapper.treeToValue(node, MembershipUpdateRequestEvent::class.java)
        membershipCommandService.lockMembership(event.userId)
        executeIdempotently(
            eventId = event.eventId,
            eventDescription = "멤버십",
            logger = log,
            existsCheck = { membershipEventLogRepository.existsByEventId(event.eventId) }
        ) {
            membershipCommandService.addPurchaseAmount(event.userId, event.amount)
            applyPendingReverts(event)

            membershipEventLogRepository.save(
                MembershipEventLog(
                    eventId = event.eventId,
                    paymentId = event.paymentId,
                    orderId = event.orderId
                )
            )

            log.info("멤버십 업데이트 완료: userId={}, amount={}", event.userId, event.amount)
        }
    }

    private fun applyPendingReverts(event: MembershipUpdateRequestEvent) {
        val pendingReverts = membershipPendingRevertRepository.findByPaymentIdOrderByIdAsc(event.paymentId)
        pendingReverts.forEach { pendingRevert ->
            if (!membershipEventLogRepository.existsByEventId(pendingRevert.eventId)) {
                membershipCommandService.revertPurchaseAmount(event.userId, pendingRevert.amount)

                membershipEventLogRepository.save(
                    MembershipEventLog(
                        eventId = pendingRevert.eventId,
                        paymentId = pendingRevert.paymentId,
                        orderId = pendingRevert.orderId,
                        type = MembershipEventType.REVERT
                    )
                )

                log.info(
                    "더하기보다 먼저 와 있던 멤버십 되돌리기 반영: userId={}, paymentId={}, eventId={}, amount={}",
                    event.userId, pendingRevert.paymentId, pendingRevert.eventId, pendingRevert.amount
                )
            }
        }
        membershipPendingRevertRepository.deleteAll(pendingReverts)
    }

    private fun revert(event: MembershipRevertRequestEvent) {
        membershipCommandService.lockMembership(event.userId)
        executeIdempotently(
            eventId = event.eventId,
            eventDescription = "멤버십 되돌리기",
            logger = log,
            existsCheck = { membershipEventLogRepository.existsByEventId(event.eventId) }
        ) {
            if (!membershipEventLogRepository.existsPurchaseByPaymentId(event.paymentId, MembershipEventType.PURCHASE)) {
                membershipPendingRevertService.recordIfAbsent(
                    eventId = event.eventId,
                    userId = event.userId,
                    paymentId = event.paymentId,
                    orderId = event.orderId,
                    amount = event.amount
                )
                log.info(
                    "더하기보다 먼저 온 멤버십 되돌리기를 적어 두고 더하기를 기다림: userId={}, paymentId={}, eventId={}, amount={}",
                    event.userId, event.paymentId, event.eventId, event.amount
                )
                return
            }

            membershipCommandService.revertPurchaseAmount(event.userId, event.amount)

            membershipEventLogRepository.save(
                MembershipEventLog(
                    eventId = event.eventId,
                    paymentId = event.paymentId,
                    orderId = event.orderId,
                    type = MembershipEventType.REVERT
                )
            )
            membershipPendingRevertRepository.deleteByEventId(event.eventId)

            log.info(
                "멤버십 되돌리기 완료: userId={}, amount={}, reason={}, refundId={}",
                event.userId, event.amount, event.reason, event.refundId
            )
        }
    }
}
