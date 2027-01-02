package com.hoppingmall.consistency.check

import com.hoppingmall.consistency.config.ConsistencyProperties
import com.hoppingmall.consistency.invariant.InvariantDefinition
import com.hoppingmall.consistency.source.SourceDatabases

class RefundFollowUpCheck(
    sources: SourceDatabases,
    properties: ConsistencyProperties
) : LongKeyCheck(sources, properties) {

    override val invariantId: String = "INV-16"

    override fun keyOfEntity(entityKey: String): Long? = entityKey.toLongOrNull()

    override fun evaluate(definition: InvariantDefinition, keys: Set<Long>): List<Map<String, Any?>> {
        val refunds = lookup(definition, "refunds-by-id", keys)
        val steps = lookup(definition, "steps-by-refund", refunds.mapNotNull { it["refund_id"] })
            .associateBy { keyOf(it, "refund_id") }
        return refunds.mapNotNull { refund ->
            val done = steps[keyOf(refund, "refund_id")]
            if ((done?.get("finished") as Number?)?.toInt() == 1) null
            else refund + ("done_steps" to done?.get("done_steps"))
        }
    }
}
