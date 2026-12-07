package com.hoppingmall.user.exception.membership

import com.hoppingmall.common.BusinessException

class MembershipAccessDeniedException : BusinessException(MembershipErrorCode.MEMBERSHIP_ACCESS_DENIED)
