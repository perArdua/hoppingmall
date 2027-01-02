package com.hoppingmall.order.shipping.exception

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.shipping.exception.code.ShippingErrorCode

class ShippingPaymentUnavailableException : BusinessException(ShippingErrorCode.SHIPPING_PAYMENT_UNAVAILABLE)
