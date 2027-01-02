package com.hoppingmall.order.shipping.exception

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.shipping.exception.code.ShippingErrorCode

class ShippingPaymentNotValidException : BusinessException(ShippingErrorCode.SHIPPING_PAYMENT_NOT_VALID)
