package com.hoppingmall.order.internal

object SettlementShipping {

    private const val NOT_ALL_REFUNDED_WHEN_ORDER_DELIVERED = """
                  GROUP BY sold.seller_id
                  HAVING SUM(sold.quantity) > (
                    SELECT COALESCE(SUM(early_item.quantity), 0)
                    FROM refunds early
                    JOIN refund_items early_item ON early_item.refund_id = early.id AND early_item.deleted_at IS NULL
                    WHERE early.order_id = o.id
                      AND early.seller_id = sold.seller_id
                      AND early.status = 'COMPLETED'
                      AND early.completed_at <= o.updated_at
                      AND early.deleted_at IS NULL
                  )
    """

    const val OFFERED = """
              (
                (o.status = 'DELIVERED' AND (
                  s.id IS NOT NULL
                  OR NOT EXISTS (
                    SELECT 1 FROM shippings others
                    WHERE others.order_id = o.id AND others.seller_id <> :sellerId
                      AND others.status = 'DELIVERED' AND others.deleted_at IS NULL
                  )
                  OR EXISTS (
                    SELECT 1 FROM order_items sold
                    WHERE sold.order_id = o.id AND sold.seller_id = :sellerId
                    $NOT_ALL_REFUNDED_WHEN_ORDER_DELIVERED
                  )
                ))
                OR (o.status = 'REFUNDED' AND s.id IS NOT NULL)
                OR (o.status = 'SHIPPED' AND s.seller_id IS NOT NULL AND s.delivered_at IS NOT NULL)
              )
    """

    const val ARRIVED_AT = "COALESCE(s.delivered_at, CASE WHEN o.status = 'DELIVERED' THEN o.updated_at ELSE s.updated_at END)"

    const val FIND_DELIVERED_AS_WHOLE = """
            SELECT s.id FROM shippings s
            JOIN orders o ON o.id = s.order_id
            WHERE s.order_id = :orderId
              AND s.seller_id IS NOT NULL
              AND s.status = 'DELIVERED'
              AND s.deleted_at IS NULL
              AND o.status = 'DELIVERED'
              AND NOT EXISTS (SELECT 1 FROM shippings others WHERE others.order_id = o.id AND others.id <> s.id)
              AND EXISTS (
                SELECT 1 FROM order_items sold
                WHERE sold.order_id = o.id AND sold.seller_id <> s.seller_id
                $NOT_ALL_REFUNDED_WHEN_ORDER_DELIVERED
              )
    """
}
