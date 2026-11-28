CREATE TABLE inventory_stock (
    sku_id BIGINT NOT NULL PRIMARY KEY,
    physical BIGINT NOT NULL,
    reserved BIGINT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_stock_sku FOREIGN KEY (sku_id) REFERENCES catalog_sku(id),
    CONSTRAINT ck_stock_balance CHECK (physical >= 0 AND reserved >= 0 AND reserved <= physical),
    CONSTRAINT ck_stock_version CHECK (version >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

-- order_id is a trusted caller's logical key. The production order table is introduced later.
CREATE TABLE inventory_reservation (
    order_id BIGINT NOT NULL PRIMARY KEY,
    buyer_id BIGINT NOT NULL,
    request_hash CHAR(64) NOT NULL,
    creation_token CHAR(36) NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'RESERVED',
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT ck_reservation_order CHECK (order_id > 0),
    CONSTRAINT ck_reservation_state CHECK (state IN ('RESERVED','RELEASED')),
    CONSTRAINT fk_reservation_buyer FOREIGN KEY (buyer_id) REFERENCES app_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE inventory_reservation_line (
    order_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL,
    quantity INT NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'RESERVED',
    PRIMARY KEY (order_id,sku_id),
    CONSTRAINT fk_reservation_line_order FOREIGN KEY (order_id) REFERENCES inventory_reservation(order_id),
    CONSTRAINT fk_reservation_line_stock FOREIGN KEY (sku_id) REFERENCES inventory_stock(sku_id),
    CONSTRAINT ck_reservation_quantity CHECK (quantity BETWEEN 1 AND 999),
    CONSTRAINT ck_reservation_line_state CHECK (state IN ('RESERVED','RELEASED')),
    INDEX ix_reservation_line_sku (sku_id,state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE inventory_event (
    id CHAR(36) NOT NULL PRIMARY KEY,
    sku_id BIGINT NOT NULL,
    order_id BIGINT NULL,
    kind VARCHAR(16) NOT NULL,
    stock_version BIGINT NOT NULL,
    before_physical BIGINT NOT NULL,
    before_reserved BIGINT NOT NULL,
    after_physical BIGINT NOT NULL,
    after_reserved BIGINT NOT NULL,
    reason VARCHAR(255) NOT NULL,
    actor_user_id BIGINT NULL,
    trace_id CHAR(36) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_inventory_event_stock FOREIGN KEY (sku_id) REFERENCES inventory_stock(sku_id),
    CONSTRAINT fk_inventory_event_order FOREIGN KEY (order_id) REFERENCES inventory_reservation(order_id),
    CONSTRAINT fk_inventory_event_actor FOREIGN KEY (actor_user_id) REFERENCES app_user(id),
    CONSTRAINT ck_inventory_event_kind CHECK (kind IN ('INITIALIZE','ADJUST','RESERVE','RELEASE')),
    CONSTRAINT ck_inventory_event_version CHECK (stock_version >= 0),
    CONSTRAINT ck_inventory_event_order CHECK ((order_id IS NULL AND kind IN ('INITIALIZE','ADJUST')) OR (order_id IS NOT NULL AND kind IN ('RESERVE','RELEASE'))),
    CONSTRAINT ck_inventory_event_before CHECK (before_physical >= 0 AND before_reserved BETWEEN 0 AND before_physical),
    CONSTRAINT ck_inventory_event_after CHECK (after_physical >= 0 AND after_reserved BETWEEN 0 AND after_physical),
    CONSTRAINT ck_inventory_event_reason CHECK (CHAR_LENGTH(TRIM(reason)) > 0),
    CONSTRAINT uk_inventory_event_version UNIQUE (sku_id,stock_version),
    CONSTRAINT uk_inventory_event_order_kind UNIQUE (order_id,sku_id,kind),
    INDEX ix_inventory_event_sku_time (sku_id,created_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
