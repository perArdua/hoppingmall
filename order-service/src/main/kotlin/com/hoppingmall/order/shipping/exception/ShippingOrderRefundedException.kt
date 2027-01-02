package com.hoppingmall.order.shipping.exception

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.shipping.exception.code.ShippingErrorCode

class ShippingOrderRefundedException : BusinessException(ShippingErrorCode.SHIPPING_ORDER_REFUNDED)
