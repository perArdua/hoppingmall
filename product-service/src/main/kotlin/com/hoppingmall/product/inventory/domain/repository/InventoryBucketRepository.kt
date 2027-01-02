package com.hoppingmall.product.inventory.domain.repository

import com.hoppingmall.product.inventory.domain.InventoryBucket
import com.hoppingmall.product.inventory.domain.InventoryBucketId
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface InventoryBucketRepository : JpaRepository<InventoryBucket, InventoryBucketId> {

    @Query(
        "SELECT COALESCE(SUM(b.stockQuantity), 0) FROM InventoryBucket b " +
            "WHERE b.bucketNo IN :bucketNos AND b.productId = :productId"
    )
    fun sumStock(@Param("productId") productId: Long, @Param("bucketNos") bucketNos: List<Int>): Long

    @Query(
        "SELECT b.bucketNo, b.stockQuantity FROM InventoryBucket b " +
            "WHERE b.bucketNo IN :bucketNos AND b.productId = :productId"
    )
    fun findStocks(@Param("productId") productId: Long, @Param("bucketNos") bucketNos: List<Int>): List<Array<Any>>

    @Query(
        "SELECT b.productId, SUM(b.stockQuantity) FROM InventoryBucket b " +
            "WHERE b.bucketNo IN :bucketNos AND b.productId IN :productIds GROUP BY b.productId"
    )
    fun sumStockByProductIds(
        @Param("productIds") productIds: List<Long>,
        @Param("bucketNos") bucketNos: List<Int>
    ): List<Array<Any>>

    @Query(
        "SELECT b.productId, SUM(b.stockQuantity) FROM InventoryBucket b " +
            "WHERE b.bucketNo IN :bucketNos AND b.productId IN :productIds " +
            "GROUP BY b.productId HAVING COUNT(b.bucketNo) = :bucketCount"
    )
    fun sumStockOfCompleteBuckets(
        @Param("productIds") productIds: List<Long>,
        @Param("bucketNos") bucketNos: List<Int>,
        @Param("bucketCount") bucketCount: Long
    ): List<Array<Any>>

    @Query(
        value = "SELECT i.product_id FROM inventories i WHERE i.product_id > :afterProductId " +
            "AND NOT EXISTS (SELECT 1 FROM inventory_buckets b WHERE b.product_id = i.product_id) " +
            "ORDER BY i.product_id LIMIT :limit",
        nativeQuery = true
    )
    fun findProductIdsWithoutBuckets(@Param("afterProductId") afterProductId: Long, @Param("limit") limit: Int): List<Number>
}
