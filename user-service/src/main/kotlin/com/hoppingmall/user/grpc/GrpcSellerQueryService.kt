package com.hoppingmall.user.grpc

import com.hoppingmall.user.domain.repository.SellerRepository
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.devh.boot.grpc.server.service.GrpcService

@GrpcService
class GrpcSellerQueryService(
    private val sellerRepository: SellerRepository
) : SellerQueryServiceGrpcKt.SellerQueryServiceCoroutineImplBase() {

    override suspend fun findSellerByUserId(request: SellerByUserIdRequest): SellerResponse {
        if (request.userId <= 0) {
            throw StatusException(Status.INVALID_ARGUMENT.withDescription("user_id must be positive: ${request.userId}"))
        }
        val seller = withContext(Dispatchers.IO) { sellerRepository.findNullableByUserId(request.userId) }
            ?: throw StatusException(Status.NOT_FOUND.withDescription("Seller not found: userId=${request.userId}"))
        return sellerResponse {
            id = seller.id!!
            userId = seller.userId
            businessNumber = seller.businessNumber
            approvalStatus = seller.getApprovalStatus().name
        }
    }
}
