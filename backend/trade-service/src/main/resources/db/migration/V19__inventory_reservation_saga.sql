ALTER TABLE trade_order DROP CHECK ck_order_state;
ALTER TABLE trade_order ADD CONSTRAINT ck_order_state CHECK (
    state IN ('RESERVING','RESERVATION_CANCELING','RESERVATION_FAILED',
              'PENDING_PAYMENT','CLOSING','CLOSED','PAID')
);
CREATE INDEX ix_trade_order_state_created ON trade_order(state,created_at,id);

CREATE TABLE inventory_saga_outbox (
    command_id CHAR(36) PRIMARY KEY,
    order_id BIGINT NOT NULL,
    operation_version BIGINT NOT NULL,
    kind VARCHAR(16) NOT NULL,
    purpose VARCHAR(16) NOT NULL,
    payload JSON NOT NULL,
    local_context JSON NOT NULL,
    source_event_id CHAR(36),
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    lease_token CHAR(36),
    lease_until TIMESTAMP(6),
    last_error VARCHAR(64),
    result_event_id CHAR(36),
    result JSON,
    UNIQUE KEY uk_inventory_saga_order_version (order_id,operation_version),
    UNIQUE KEY uk_inventory_saga_purpose (order_id,purpose),
    UNIQUE KEY uk_inventory_saga_source_event (source_event_id),
    UNIQUE KEY uk_inventory_saga_result_event (result_event_id),
    INDEX ix_inventory_saga_dispatch (status,next_attempt_at,lease_until,command_id),
    FOREIGN KEY (order_id) REFERENCES trade_order(id),
    CHECK (operation_version > 0 AND attempts >= 0),
    CHECK ((kind='RESERVE' AND purpose='RESERVE')
        OR (kind='RELEASE' AND purpose IN ('CANCEL','CLOSE','REFUND'))
        OR (kind='SHIP' AND purpose='SHIP')
        OR (kind='RETURN' AND purpose='RETURN')),
    CHECK (status IN ('PENDING','APPLIED','REJECTED')),
    CHECK ((lease_token IS NULL) = (lease_until IS NULL)),
    CHECK ((status='PENDING' AND result_event_id IS NULL AND result IS NULL)
        OR (status<>'PENDING' AND result_event_id IS NOT NULL AND result IS NOT NULL AND lease_token IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
