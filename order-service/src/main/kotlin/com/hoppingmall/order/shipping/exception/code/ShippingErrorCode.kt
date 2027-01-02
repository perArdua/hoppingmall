package com.hoppingmall.order.shipping.exception.code

import com.hoppingmall.common.ErrorCode
import org.springframework.http.HttpStatus

enum class ShippingErrorCode(
    override val code: String,
    override val message: String,
    override val status: HttpStatus
) : ErrorCode {
    SHIPPING_NOT_FOUND("SHP001", "배송 정보를 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    SHIPPING_ALREADY_EXISTS("SHP002", "이미 배송 정보가 존재합니다.", HttpStatus.CONFLICT),
    SHIPPING_INVALID_STATUS("SHP003", "유효하지 않은 배송 상태 변경입니다.", HttpStatus.BAD_REQUEST),
    SHIPPING_ACCESS_DENIED("SHP004", "주문의 구매자·판매자·관리자만 배송 정보에 접근할 수 있습니다.", HttpStatus.FORBIDDEN),
    SHIPPING_RECIPIENT_NOT_ALLOWED("SHP005", "배송지가 있는 주문의 배송 등록에는 받는 사람 값을 보낼 수 없습니다.", HttpStatus.BAD_REQUEST),
    SHIPPING_SELF_ORDER("SHP006", "자기 주문의 배송은 등록하거나 바꿀 수 없습니다.", HttpStatus.FORBIDDEN),
    SHIPPING_ORDER_REFUNDED("SHP007", "환불이 끝나 보낼 상품이 남아 있지 않아 배송할 수 없습니다.", HttpStatus.CONFLICT),
    SHIPPING_PAYMENT_NOT_VALID("SHP008", "결제가 취소되었거나 완료되지 않은 주문이라 배송을 시작할 수 없습니다. 상품을 보내지 말고 주문이 취소되는지 확인해 주세요.", HttpStatus.CONFLICT),
    SHIPPING_PAYMENT_UNAVAILABLE("SHP009", "결제 상태를 지금 확인할 수 없어 배송을 시작하지 않았습니다. 잠시 후 다시 시도해 주세요.", HttpStatus.SERVICE_UNAVAILABLE),
    SHIPPING_STOCK_NOT_CONFIRMED("SHP010", "재고가 아직 확정되지 않아 배송을 시작할 수 없습니다. 상품을 아직 보내지 마세요. 재고가 확정되면 배송을 시작할 수 있고, 확정되지 않으면 주문이 자동으로 취소됩니다.", HttpStatus.CONFLICT),
    SHIPPING_SELLER_REQUIRED("SHP011", "판매자가 여럿인 주문입니다. 어느 판매자의 배송인지 seller_id로 보내 주세요.", HttpStatus.BAD_REQUEST),
    SHIPPING_SELLER_NOT_IN_ORDER("SHP012", "이 주문에 상품이 없는 판매자입니다. seller_id를 확인해 주세요.", HttpStatus.BAD_REQUEST),
}
