-- V18 Trade schema only. One read-only SELECT; no repair, no provider JOIN, no PII.
-- Run on the primary in a READ ONLY, REPEATABLE READ consistent snapshot.
-- Zero counts on an empty database are NOT transaction acceptance evidence.
SELECT checks.check_name, checks.violations,
       (SELECT COUNT(*) FROM trade_order) AS orders_observed
FROM (
 SELECT 'stock_reserved' AS check_name, COUNT(*) AS violations
 FROM inventory_stock s WHERE s.reserved <> COALESCE((SELECT SUM(l.quantity)
 FROM inventory_reservation_line l WHERE l.sku_id=s.sku_id AND l.state='RESERVED'),0)
 UNION ALL
 SELECT 'snapshot_subtotal', COUNT(*) FROM price_snapshot p
 WHERE p.subtotal_cents <> COALESCE((SELECT SUM(CAST(l.unit_price_cents AS DECIMAL(65,0))*l.quantity)
 FROM price_snapshot_line l WHERE l.order_id=p.order_id),0)
 UNION ALL
 SELECT 'order_core_links', COUNT(*) FROM trade_order o
 WHERE NOT EXISTS(SELECT 1 FROM price_snapshot p WHERE p.order_id=o.id AND p.buyer_id=o.buyer_id)
 OR NOT EXISTS(SELECT 1 FROM inventory_reservation r WHERE r.order_id=o.id AND r.buyer_id=o.buyer_id)
 OR NOT EXISTS(SELECT 1 FROM order_request r WHERE r.order_id=o.id AND r.buyer_id=o.buyer_id)
 UNION ALL
 SELECT 'order_line_quantities', COUNT(*) FROM trade_order o WHERE
 EXISTS(SELECT 1 FROM price_snapshot_line p LEFT JOIN inventory_reservation_line l
 ON l.order_id=p.order_id AND l.sku_id=p.sku_id
 WHERE p.order_id=o.id AND (l.sku_id IS NULL OR l.quantity<>p.quantity))
 OR EXISTS(SELECT 1 FROM inventory_reservation_line l LEFT JOIN price_snapshot_line p
 ON p.order_id=l.order_id AND p.sku_id=l.sku_id WHERE l.order_id=o.id AND p.sku_id IS NULL)
 UNION ALL
 SELECT 'coupon_issued', COUNT(*) FROM coupon_campaign c
 WHERE c.issued<>(SELECT COUNT(*) FROM coupon_claim x WHERE x.campaign_id=c.id)
 UNION ALL
 SELECT 'reserved_coupon_snapshot', COUNT(*) FROM coupon_claim c
 WHERE c.state='RESERVED' AND NOT EXISTS(SELECT 1 FROM price_snapshot p
 WHERE p.order_id=c.reserved_order AND p.coupon_claim_id=c.id AND p.buyer_id=c.buyer_id)
 UNION ALL
 SELECT 'payment_snapshot', COUNT(*) FROM trade_order o LEFT JOIN trade_payment t ON t.order_id=o.id
 LEFT JOIN price_snapshot p ON p.order_id=o.id
 WHERE (o.state='PAID' AND t.order_id IS NULL) OR
 (t.order_id IS NOT NULL AND (o.state<>'PAID' OR p.order_id IS NULL OR t.amount_cents<>p.payable_cents OR t.currency<>'CNY'))
 UNION ALL
 SELECT 'refund_payment', COUNT(*) FROM trade_refund r LEFT JOIN trade_payment p ON p.order_id=r.order_id
 WHERE p.order_id IS NULL OR r.payment_id<>p.payment_id OR r.amount_cents<>p.amount_cents
 UNION ALL
 SELECT 'closed_resources', COUNT(*) FROM trade_order o LEFT JOIN inventory_reservation r ON r.order_id=o.id
 LEFT JOIN price_snapshot p ON p.order_id=o.id LEFT JOIN coupon_claim c ON c.id=p.coupon_claim_id
 WHERE o.state='CLOSED' AND (r.order_id IS NULL OR r.state<>'RELEASED' OR c.state IN ('RESERVED','USED')
 OR EXISTS(SELECT 1 FROM inventory_reservation_line l WHERE l.order_id=o.id AND l.state<>'RELEASED'))
 UNION ALL
 SELECT 'outbox_header', COUNT(*) FROM trade_outbox e WHERE
 NOT(JSON_UNQUOTE(JSON_EXTRACT(e.payload,'$.eventId'))<=>e.event_id)
 OR NOT(JSON_UNQUOTE(JSON_EXTRACT(e.payload,'$.orderId'))<=>CAST(e.order_id AS CHAR))
 OR NOT(JSON_UNQUOTE(JSON_EXTRACT(e.payload,'$.aggregateId'))<=>CAST(e.order_id AS CHAR))
 OR NOT(JSON_UNQUOTE(JSON_EXTRACT(e.payload,'$.eventType'))<=>e.event_type)
 OR NOT(JSON_UNQUOTE(JSON_EXTRACT(e.payload,'$.version'))<=>CAST(e.aggregate_version AS CHAR))
) AS checks ORDER BY checks.check_name;
