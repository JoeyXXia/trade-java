ALTER TABLE trade_refund DROP CHECK ck_return_state;
ALTER TABLE trade_refund ADD CONSTRAINT ck_return_state CHECK(return_state IN ('NOT_REQUIRED','PENDING','RECEIVED'));
ALTER TABLE inventory_reservation DROP CHECK ck_reservation_state;
ALTER TABLE inventory_reservation ADD CONSTRAINT ck_reservation_state CHECK(state IN ('RESERVED','RELEASED','SHIPPED','RETURNED'));
ALTER TABLE inventory_reservation_line DROP CHECK ck_reservation_line_state;
ALTER TABLE inventory_reservation_line ADD CONSTRAINT ck_reservation_line_state CHECK(state IN ('RESERVED','RELEASED','SHIPPED','RETURNED'));
ALTER TABLE inventory_event DROP CHECK ck_inventory_event_kind, DROP CHECK ck_inventory_event_order;
ALTER TABLE inventory_event ADD CONSTRAINT ck_inventory_event_kind CHECK(kind IN ('INITIALIZE','ADJUST','RESERVE','RELEASE','SHIP','RETURN')),
 ADD CONSTRAINT ck_inventory_event_order CHECK((order_id IS NULL AND kind IN ('INITIALIZE','ADJUST')) OR (order_id IS NOT NULL AND kind IN ('RESERVE','RELEASE','SHIP','RETURN')));
CREATE TABLE return_receipt (
 order_id BIGINT PRIMARY KEY, event_id CHAR(36) NOT NULL UNIQUE, actor_id BIGINT NOT NULL,
 received_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(order_id) REFERENCES trade_order(id), FOREIGN KEY(actor_id) REFERENCES app_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
ALTER TABLE trade_outbox DROP CHECK ck_outbox_kind;
ALTER TABLE trade_outbox ADD CONSTRAINT ck_outbox_kind CHECK(event_type IN ('ORDER_CREATED','ORDER_PAID','REFUND_SUCCEEDED','ORDER_SHIPPED','ORDER_DELIVERED','ORDER_RETURNED') AND schema_version=1 AND state='PENDING');
