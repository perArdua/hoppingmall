package com.hoppingmall.order.shipping.exception

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.shipping.exception.code.ShippingErrorCode

class ShippingSellerRequiredException : BusinessException(ShippingErrorCode.SHIPPING_SELLER_REQUIRED)
