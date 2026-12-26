package com.hoppingmall.order.port

import com.hoppingmall.common.http.HttpConflictAnswerPredicate

class PaymentCancelInProgressPredicate : HttpConflictAnswerPredicate("PAY013")
