package com.hoppingmall.consistency.check

import com.hoppingmall.consistency.config.ConsistencyProperties
import com.hoppingmall.consistency.invariant.InvariantDefinition
import com.hoppingmall.consistency.source.SourceDatabases

class StalledRowCheck(
    override val invariantId: String,
    sources: SourceDatabases,
    properties: ConsistencyProperties
) : LongKeyCheck(sources, properties) {

    override fun keyOfEntity(entityKey: String): Long? = entityKey.toLongOrNull()

    override fun evaluate(definition: InvariantDefinition, keys: Set<Long>): List<Map<String, Any?>> =
        lookup(definition, "rows-by-id", keys)
}
