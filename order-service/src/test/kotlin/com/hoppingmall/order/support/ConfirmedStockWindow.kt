package com.hoppingmall.order.support

import com.hoppingmall.order.order.service.StockConfirmationWindow
import org.mockito.kotlin.mock

fun confirmedStockWindow(): StockConfirmationWindow =
    StockConfirmationWindow(mock(), sagaTimeoutMs = 300_000, scanIntervalMs = 60_000)
