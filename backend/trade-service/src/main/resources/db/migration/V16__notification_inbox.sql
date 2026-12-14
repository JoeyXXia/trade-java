CREATE TABLE notification_inbox (
 consumer VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 processed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(consumer,event_id)
);
CREATE TABLE order_notification (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 order_id BIGINT NOT NULL,
 buyer_id BIGINT NOT NULL,
 kind VARCHAR(32) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_notification_business(order_id,kind),
 CONSTRAINT fk_notification_order FOREIGN KEY(order_id) REFERENCES trade_order(id),
 CONSTRAINT fk_notification_buyer FOREIGN KEY(buyer_id) REFERENCES app_user(id),
 CONSTRAINT ck_notification_kind CHECK(kind='PAYMENT_RECEIVED')
);
