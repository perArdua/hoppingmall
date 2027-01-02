package com.hoppingmall.order.shipping.exception

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.shipping.exception.code.ShippingErrorCode

class ShippingSellerNotInOrderException : BusinessException(ShippingErrorCode.SHIPPING_SELLER_NOT_IN_ORDER)
