ALTER TABLE trade_order DROP CHECK ck_order_state;
ALTER TABLE trade_order ADD CONSTRAINT ck_order_state CHECK(state IN ('PENDING_PAYMENT','PAID'));
ALTER TABLE coupon_claim DROP CHECK ck_coupon_state;
ALTER TABLE coupon_claim ADD CONSTRAINT ck_coupon_state CHECK(
 (state='AVAILABLE' AND reserved_order IS NULL) OR
 (state IN ('RESERVED','USED') AND reserved_order IS NOT NULL AND reserved_order>0));
ALTER TABLE trade_outbox DROP CHECK ck_outbox_kind;
ALTER TABLE trade_outbox ADD CONSTRAINT ck_outbox_kind CHECK(event_type IN ('ORDER_CREATED','ORDER_PAID') AND schema_version=1 AND state='PENDING');
CREATE TABLE trade_payment_attempt (
 order_id BIGINT PRIMARY KEY, intent_id VARCHAR(64) NOT NULL UNIQUE,
 amount_cents BIGINT NOT NULL, currency CHAR(3) NOT NULL,
 CONSTRAINT ck_attempt_money CHECK(amount_cents>0 AND currency='CNY'),
 FOREIGN KEY(order_id) REFERENCES trade_order(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
CREATE TABLE trade_payment (
 order_id BIGINT PRIMARY KEY, intent_id VARCHAR(64) NOT NULL UNIQUE,
 payment_id CHAR(36) NOT NULL UNIQUE, event_id CHAR(36) NOT NULL UNIQUE,
 amount_cents BIGINT NOT NULL, currency CHAR(3) NOT NULL,
 payload_hash CHAR(64) NOT NULL, paid_at TIMESTAMP(6) NOT NULL,
 CONSTRAINT ck_trade_payment_money CHECK(amount_cents>0 AND currency='CNY'),
 FOREIGN KEY(order_id) REFERENCES trade_order(id),
 FOREIGN KEY(intent_id) REFERENCES trade_payment_attempt(intent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
