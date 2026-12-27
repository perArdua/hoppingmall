package com.hoppingmall.order.support

import com.hoppingmall.order.order.domain.StockRestoration
import com.hoppingmall.order.order.domain.repository.StockRestorationRepository
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock

fun pendingStockRestorations(): StockRestorationRepository {
    val repository = mock<StockRestorationRepository>()
    Mockito.lenient().`when`(repository.findStatusByOrderId(any())).thenReturn(StockRestoration.PENDING)
    return repository
}
