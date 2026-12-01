CREATE TABLE trade_order (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 buyer_id BIGINT NOT NULL,
 state VARCHAR(32) NOT NULL DEFAULT 'PENDING_PAYMENT',
 receiver VARCHAR(64) NOT NULL,
 address VARCHAR(500) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 CONSTRAINT ck_order_state CHECK (state='PENDING_PAYMENT'),
 FOREIGN KEY(buyer_id) REFERENCES app_user(id),
 INDEX ix_order_buyer (buyer_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
CREATE TABLE order_request (
 buyer_id BIGINT NOT NULL,
 operation VARCHAR(32) NOT NULL,
 request_key VARCHAR(128) NOT NULL,
 request_hash CHAR(64) NOT NULL,
 order_id BIGINT NOT NULL UNIQUE,
 PRIMARY KEY(buyer_id,operation,request_key),
 CONSTRAINT ck_order_operation CHECK(operation='CREATE_ORDER'),
 FOREIGN KEY(buyer_id) REFERENCES app_user(id),
 FOREIGN KEY(order_id) REFERENCES trade_order(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
CREATE TABLE trade_outbox (
 event_id CHAR(36) PRIMARY KEY,
 order_id BIGINT NOT NULL,
 event_type VARCHAR(32) NOT NULL,
 schema_version INT NOT NULL,
 payload JSON NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE(order_id,event_type),
 CONSTRAINT ck_outbox_kind CHECK(event_type='ORDER_CREATED' AND schema_version=1 AND state='PENDING'),
 FOREIGN KEY(order_id) REFERENCES trade_order(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
