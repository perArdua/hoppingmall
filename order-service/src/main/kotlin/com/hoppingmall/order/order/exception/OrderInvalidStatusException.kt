package com.hoppingmall.order.order.exception

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.code.OrderErrorCode

class OrderInvalidStatusException(
    val status: OrderStatus? = null
) : BusinessException(OrderErrorCode.ORDER_INVALID_STATUS)
