CREATE TABLE flash_sale_activity (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    title VARCHAR(128) NOT NULL,
    sku_id BIGINT NOT NULL,
    sale_price_cents BIGINT NOT NULL,
    total_quantity INT NOT NULL,
    per_user_limit INT NOT NULL DEFAULT 1,
    starts_at TIMESTAMP(6) NOT NULL,
    ends_at TIMESTAMP(6) NOT NULL,
    epoch CHAR(36) NOT NULL,
    created_by BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (sku_id) REFERENCES catalog_sku(id),
    FOREIGN KEY (created_by) REFERENCES app_user(id),
    CHECK (sale_price_cents > 0 AND sale_price_cents <= 9223372036854774807),
    CHECK (total_quantity > 0 AND per_user_limit = 1),
    CHECK (starts_at < ends_at),
    INDEX ix_flash_sale_window (starts_at,ends_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE purchase_attempt (
    id CHAR(36) PRIMARY KEY,
    activity_id BIGINT NOT NULL,
    buyer_id BIGINT NOT NULL,
    epoch CHAR(36) NOT NULL,
    quantity INT NOT NULL DEFAULT 1,
    sale_price_cents BIGINT NOT NULL,
    state VARCHAR(32) NOT NULL DEFAULT 'PENDING_ADMISSION',
    qualification_held BOOLEAN NOT NULL DEFAULT TRUE,
    active_buyer_id BIGINT GENERATED ALWAYS AS (
        CASE WHEN qualification_held THEN buyer_id ELSE NULL END
    ) STORED,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_attempt_active_buyer (activity_id,active_buyer_id),
    FOREIGN KEY (activity_id) REFERENCES flash_sale_activity(id),
    FOREIGN KEY (buyer_id) REFERENCES app_user(id),
    CHECK (quantity = 1 AND sale_price_cents > 0),
    CHECK (state = 'PENDING_ADMISSION' AND qualification_held = TRUE)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
