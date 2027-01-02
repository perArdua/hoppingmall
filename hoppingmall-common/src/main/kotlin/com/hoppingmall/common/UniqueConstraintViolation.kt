package com.hoppingmall.common

import org.hibernate.exception.ConstraintViolationException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import java.sql.SQLException

private const val UNKNOWN_CONSTRAINT = "unknown"
private const val MYSQL_DUPLICATE_ENTRY = 1062
private const val MAX_CAUSE_DEPTH = 16

internal fun DataIntegrityViolationException.isUniqueViolation(): Boolean =
    this is DuplicateKeyException || causes().any { cause ->
        when (cause) {
            is ConstraintViolationException -> cause.kind == ConstraintViolationException.ConstraintKind.UNIQUE
            is SQLException -> cause.errorCode == MYSQL_DUPLICATE_ENTRY
            else -> false
        }
    }

internal fun DataIntegrityViolationException.violatedConstraintName(): String =
    causes().filterIsInstance<ConstraintViolationException>().firstNotNullOfOrNull { it.constraintName } ?: UNKNOWN_CONSTRAINT

private fun Throwable.causes(): Sequence<Throwable> =
    generateSequence(this) { current -> current.cause?.takeIf { it !== current } }.take(MAX_CAUSE_DEPTH)
