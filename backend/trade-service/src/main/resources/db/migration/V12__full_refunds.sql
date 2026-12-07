CREATE TABLE trade_refund (
 order_id BIGINT PRIMARY KEY, refund_id VARCHAR(64) NOT NULL UNIQUE,
 payment_id CHAR(36) NOT NULL UNIQUE, amount_cents BIGINT NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'REQUESTED', event_id CHAR(36) NULL UNIQUE,
 payload_hash CHAR(64) NULL, refunded_at TIMESTAMP(6) NULL,
 CONSTRAINT ck_refund CHECK(amount_cents>0 AND
 ((state='REQUESTED' AND event_id IS NULL AND payload_hash IS NULL AND refunded_at IS NULL) OR
 (state='SUCCEEDED' AND event_id IS NOT NULL AND payload_hash IS NOT NULL AND refunded_at IS NOT NULL))),
 FOREIGN KEY(order_id) REFERENCES trade_order(id),
 FOREIGN KEY(payment_id) REFERENCES trade_payment(payment_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
ALTER TABLE trade_outbox DROP CHECK ck_outbox_kind;
ALTER TABLE trade_outbox ADD CONSTRAINT ck_outbox_kind CHECK(event_type IN ('ORDER_CREATED','ORDER_PAID','REFUND_SUCCEEDED') AND schema_version=1 AND state='PENDING');
