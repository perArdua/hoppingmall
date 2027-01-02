package com.hoppingmall.order.shipping.domain.repository

import com.hoppingmall.order.internal.SettlementShipping
import com.hoppingmall.order.shipping.domain.Shipping
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository

@Repository
interface ShippingRepository : JpaRepository<Shipping, Long> {
    fun findAllByOrderIdOrderById(orderId: Long): List<Shipping>

    @Query("SELECT s.orderId FROM Shipping s WHERE s.id = :id")
    fun findOrderIdById(@Param("id") id: Long): Long?

    @Query(value = "SELECT order_id FROM shippings WHERE id = :id FOR UPDATE", nativeQuery = true)
    fun lockOrderIdById(@Param("id") id: Long): Long?

    @Query(value = SettlementShipping.FIND_DELIVERED_AS_WHOLE, nativeQuery = true)
    fun findIdDeliveredAsWhole(@Param("orderId") orderId: Long): Long?

    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE shippings SET seller_id = NULL WHERE id = :id", nativeQuery = true)
    fun coverWholeOrder(@Param("id") id: Long): Int
}
