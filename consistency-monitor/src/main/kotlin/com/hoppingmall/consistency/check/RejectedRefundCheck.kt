package com.hoppingmall.consistency.check

import com.hoppingmall.consistency.config.ConsistencyProperties
import com.hoppingmall.consistency.invariant.InvariantDefinition
import com.hoppingmall.consistency.source.SourceDatabases

class RejectedRefundCheck(
    sources: SourceDatabases,
    properties: ConsistencyProperties
) : LongKeyCheck(sources, properties) {

    override val invariantId: String = "INV-15"

    override fun keyOfEntity(entityKey: String): Long? = entityKey.toLongOrNull()

    override fun evaluate(definition: InvariantDefinition, keys: Set<Long>): List<Map<String, Any?>> {
        val refunds = lookup(definition, "refunds-by-id", keys)
        val logs = lookup(definition, "refund-logs-by-refund", refunds.mapNotNull { it["refund_id"] })
            .groupBy { keyOf(it, "refund_id") }
        return refunds.flatMap { refund ->
            logs[keyOf(refund, "refund_id")].orEmpty().map { log ->
                refund + mapOf("event_id" to log["event_id"], "event_logged_at" to log["event_logged_at"])
            }
        }
    }
}
