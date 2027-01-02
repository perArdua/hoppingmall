package com.hoppingmall.order.order.exception

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.order.exception.code.OrderErrorCode

class OrderPartiallyShippedException : BusinessException(OrderErrorCode.ORDER_PARTIALLY_SHIPPED)
