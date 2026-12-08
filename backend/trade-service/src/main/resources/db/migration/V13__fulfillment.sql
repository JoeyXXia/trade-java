CREATE TABLE order_fulfillment (
 order_id BIGINT PRIMARY KEY, state VARCHAR(16) NOT NULL, tracking_id VARCHAR(64) NULL UNIQUE,
 CONSTRAINT ck_fulfillment CHECK((state='PICKED' AND tracking_id IS NULL) OR (state IN ('SHIPPED','DELIVERED') AND tracking_id IS NOT NULL)),
 FOREIGN KEY(order_id) REFERENCES trade_order(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
CREATE TABLE fulfillment_event (
 event_id CHAR(36) PRIMARY KEY, order_id BIGINT NOT NULL, kind VARCHAR(16) NOT NULL,
 actor_id BIGINT NOT NULL, created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE(order_id,kind), CHECK(kind IN ('PICKED','SHIPPED','DELIVERED')),
 FOREIGN KEY(order_id) REFERENCES order_fulfillment(order_id), FOREIGN KEY(actor_id) REFERENCES app_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
ALTER TABLE trade_refund ADD COLUMN return_state VARCHAR(16) NOT NULL DEFAULT 'NOT_REQUIRED', ADD CONSTRAINT ck_return_state CHECK(return_state IN ('NOT_REQUIRED','PENDING'));
ALTER TABLE inventory_reservation DROP CHECK ck_reservation_state;
ALTER TABLE inventory_reservation ADD CONSTRAINT ck_reservation_state CHECK(state IN ('RESERVED','RELEASED','SHIPPED'));
ALTER TABLE inventory_reservation_line DROP CHECK ck_reservation_line_state;
ALTER TABLE inventory_reservation_line ADD CONSTRAINT ck_reservation_line_state CHECK(state IN ('RESERVED','RELEASED','SHIPPED'));
ALTER TABLE inventory_event DROP CHECK ck_inventory_event_kind, DROP CHECK ck_inventory_event_order;
ALTER TABLE inventory_event ADD CONSTRAINT ck_inventory_event_kind CHECK(kind IN ('INITIALIZE','ADJUST','RESERVE','RELEASE','SHIP')),
 ADD CONSTRAINT ck_inventory_event_order CHECK((order_id IS NULL AND kind IN ('INITIALIZE','ADJUST')) OR (order_id IS NOT NULL AND kind IN ('RESERVE','RELEASE','SHIP')));
ALTER TABLE trade_outbox DROP CHECK ck_outbox_kind;
ALTER TABLE trade_outbox ADD CONSTRAINT ck_outbox_kind CHECK(event_type IN ('ORDER_CREATED','ORDER_PAID','REFUND_SUCCEEDED','ORDER_SHIPPED','ORDER_DELIVERED') AND schema_version=1 AND state='PENDING');
