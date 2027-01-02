package com.hoppingmall.order.order.exception.code

import com.hoppingmall.common.ErrorCode
import org.springframework.http.HttpStatus

enum class OrderErrorCode(
    override val code: String,
    override val message: String,
    override val status: HttpStatus
) : ErrorCode {
    ORDER_NOT_FOUND("ORD001", "주문을 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    ORDER_ACCESS_DENIED("ORD002", "본인의 주문만 조회할 수 있습니다.", HttpStatus.FORBIDDEN),
    ORDER_INVALID_STATUS("ORD003", "유효하지 않은 주문 상태 변경입니다.", HttpStatus.BAD_REQUEST),
    ORDER_EMPTY_ITEMS("ORD004", "주문 항목이 비어있습니다.", HttpStatus.BAD_REQUEST),
    ORDER_PRODUCT_NOT_FOUND("ORD005", "상품을 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    ORDER_OUT_OF_STOCK("ORD007", "재고가 부족합니다.", HttpStatus.CONFLICT),
    ORDER_BUSY("ORD008", "주문이 몰려 처리할 수 없습니다. 잠시 후 다시 시도해주세요.", HttpStatus.TOO_MANY_REQUESTS),
    ORDER_RESERVATION_FENCED("ORD009", "재고 예약이 만료 처리되었습니다. 다시 주문해주세요.", HttpStatus.CONFLICT),
    ORDER_PRODUCT_UNAVAILABLE("ORD010", "상품 정보를 확인할 수 없습니다. 잠시 후 다시 시도해주세요.", HttpStatus.SERVICE_UNAVAILABLE),
    ORDER_TOTAL_AMOUNT_EXCEEDED("ORD011", "주문 합계는 99,999,999.99원을 넘을 수 없습니다.", HttpStatus.BAD_REQUEST),
    ORDER_PARTIALLY_REFUNDED("ORD012", "부분 환불된 주문은 취소할 수 없습니다. 남은 수량은 환불을 요청해주세요.", HttpStatus.BAD_REQUEST),
    ORDER_SHIPPING_ADDRESS_REQUIRED("ORD013", "배송지가 없는 주문의 배송 등록에는 받는 사람 이름·전화번호·주소가 필요합니다.", HttpStatus.BAD_REQUEST),
    ORDER_PRICE_CHANGED("ORD014", "상품 가격이 바뀌었습니다. 바뀐 가격을 확인한 뒤 다시 주문해주세요.", HttpStatus.CONFLICT),
    ORDER_SELF_PURCHASE("ORD015", "자기 상품은 주문할 수 없습니다.", HttpStatus.FORBIDDEN),
    ORDER_SELF_CART_ADD("ORD016", "자기 상품은 장바구니에 담을 수 없습니다.", HttpStatus.FORBIDDEN),
    ORDER_CART_CHANGED("ORD017", "이미 주문되었거나 바뀐 장바구니입니다. 장바구니를 다시 확인한 뒤 주문해주세요.", HttpStatus.CONFLICT),
    ORDER_PARTIALLY_SHIPPED("ORD018", "이미 보낸 상품이 있어 주문 전체를 취소할 수 없습니다. 아직 보내지 않은 상품은 환불을 신청해주세요.", HttpStatus.BAD_REQUEST),
}
