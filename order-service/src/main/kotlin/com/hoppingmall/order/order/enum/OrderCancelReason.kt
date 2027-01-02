package com.hoppingmall.order.order.enum

enum class OrderCancelReason(val message: String) {
    BUYER_BEFORE_PAYMENT(
        "고객님의 요청으로 주문을 취소했습니다. 결제가 진행 중이었다면 그 결제도 취소하고, 결제된 금액은 돌려드립니다."
    ),
    BUYER_AFTER_PAYMENT(
        "고객님의 요청으로 주문을 취소했습니다. 결제하신 금액은 결제 취소로 돌려드립니다."
    ),
    PAYMENT_TIME_EXPIRED(
        "결제 대기 시간이 지나 주문이 자동으로 취소되었습니다. 결제가 늦게 완료되었다면 그 결제도 취소하고, 결제된 금액은 돌려드립니다."
    ),
    STOCK_REFUSED(
        "상품 재고를 확보하지 못해 저희가 주문을 취소했습니다. 고객님이 취소하신 것이 아니며, 결제하신 금액은 결제 취소로 돌려드립니다."
    ),
    STOCK_CONFIRM_TIMED_OUT(
        "상품 재고를 정해진 시간 안에 확인하지 못해 저희가 주문을 취소했습니다. 고객님이 취소하신 것이 아니며, 결제하신 금액은 결제 취소로 돌려드립니다."
    ),
    PAYMENT_CANCELLED(
        "이 주문의 결제가 취소되어 주문도 취소되었습니다. 결제하신 금액은 결제 취소로 돌려드립니다."
    ),
    PAYMENT_FAILED(
        "결제가 이루어지지 않아 주문이 취소되었습니다. 결제된 금액이 있다면 돌려드립니다."
    ),
    UNKNOWN(
        "주문이 취소되었습니다. 취소된 이유는 확인하지 못했습니다. 결제된 금액이 있다면 돌려드립니다."
    )
}
