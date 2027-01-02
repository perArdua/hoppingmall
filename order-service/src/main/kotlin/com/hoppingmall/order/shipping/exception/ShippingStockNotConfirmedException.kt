package com.hoppingmall.order.shipping.exception

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.shipping.exception.code.ShippingErrorCode

class ShippingStockNotConfirmedException(
    val retryAfterSeconds: Long
) : BusinessException(ShippingErrorCode.SHIPPING_STOCK_NOT_CONFIRMED)
