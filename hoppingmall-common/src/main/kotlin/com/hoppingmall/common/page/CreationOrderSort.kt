package com.hoppingmall.common.page

import com.hoppingmall.common.FieldErrorDetail
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort

object CreationOrderSort {
    const val SORT = "sort"
    private const val ID = "id"
    private val ALLOWED_PROPERTIES = setOf("createdAt", ID)
    private const val INVALID_PROPERTY = "createdAt, id 중 하나여야 합니다"

    fun pageRequest(page: Int, size: Int, sort: Sort): Pageable = PageRequest.of(page, size, resolve(sort))

    fun resolve(sort: Sort): Sort {
        val first = sort.firstOrNull() ?: return Sort.by(Sort.Direction.DESC, ID)
        if (sort.any { it.property !in ALLOWED_PROPERTIES }) {
            throw RequestRangeException(listOf(FieldErrorDetail(SORT, INVALID_PROPERTY)))
        }
        return Sort.by(first.direction, ID)
    }
}
