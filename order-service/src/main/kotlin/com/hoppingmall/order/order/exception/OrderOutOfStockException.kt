package com.hoppingmall.order.order.exception

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.order.dto.response.OrderShortStock
import com.hoppingmall.order.order.exception.code.OrderErrorCode

class OrderOutOfStockException(
    val shortStocks: List<OrderShortStock> = emptyList()
) : BusinessException(OrderErrorCode.ORDER_OUT_OF_STOCK)
