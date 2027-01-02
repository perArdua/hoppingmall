package com.hoppingmall.order.support

import com.hoppingmall.order.order.service.StockConfirmationWindow
import org.mockito.kotlin.mock

fun confirmedStockWindow(): StockConfirmationWindow =
    StockConfirmationWindow(mock(), firstDelayMs = 10_000, retryMaxMs = 60_000, scanIntervalMs = 5_000)
