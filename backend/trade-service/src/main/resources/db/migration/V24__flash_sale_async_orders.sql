ALTER TABLE flash_sale_activity
    ADD COLUMN allocated_quantity INT NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_flash_allocated CHECK (allocated_quantity BETWEEN 0 AND total_quantity);

ALTER TABLE purchase_attempt
    DROP CHECK purchase_attempt_chk_2,
    ADD COLUMN receiver VARCHAR(64) NULL,
    ADD COLUMN address VARCHAR(500) NULL,
    ADD COLUMN order_id BIGINT NULL UNIQUE,
    ADD COLUMN failure_code VARCHAR(64) NULL,
    ADD FOREIGN KEY (order_id) REFERENCES trade_order(id),
    ADD CONSTRAINT ck_attempt_workflow CHECK (qualification_held=TRUE AND (
        (state='PENDING_ADMISSION' AND receiver IS NULL AND address IS NULL AND order_id IS NULL AND failure_code IS NULL)
        OR (state='QUEUED' AND receiver IS NOT NULL AND address IS NOT NULL AND order_id IS NULL AND failure_code IS NULL)
        OR (state='ORDER_SUBMITTED' AND receiver IS NOT NULL AND address IS NOT NULL AND order_id IS NOT NULL AND failure_code IS NULL)
        OR (state='REJECTED' AND receiver IS NOT NULL AND address IS NOT NULL AND order_id IS NULL AND failure_code IS NOT NULL)
    ));

CREATE TABLE flash_sale_order_outbox (
    event_id CHAR(36) PRIMARY KEY,
    attempt_id CHAR(36) NOT NULL UNIQUE,
    epoch CHAR(36) NOT NULL,
    payload TEXT NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    lease_token CHAR(36) NULL,
    lease_until TIMESTAMP(6) NULL,
    last_error VARCHAR(64) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (attempt_id) REFERENCES purchase_attempt(id),
    CHECK (JSON_VALID(payload) AND OCTET_LENGTH(payload)<=61440),
    CHECK (state IN ('PENDING','SENT') AND attempts>=0),
    CHECK ((lease_token IS NULL AND lease_until IS NULL) OR (state='PENDING' AND lease_token IS NOT NULL AND lease_until IS NOT NULL)),
    INDEX ix_flash_outbox_due (state,next_attempt_at,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE flash_sale_order_inbox (
    event_id CHAR(36) PRIMARY KEY,
    attempt_id CHAR(36) NOT NULL UNIQUE,
    payload_hash CHAR(64) NOT NULL,
    processed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (event_id) REFERENCES flash_sale_order_outbox(event_id),
    FOREIGN KEY (attempt_id) REFERENCES purchase_attempt(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
