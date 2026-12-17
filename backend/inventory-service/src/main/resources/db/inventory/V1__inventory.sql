CREATE TABLE inventory_stock (
    sku_id BIGINT PRIMARY KEY,
    physical BIGINT NOT NULL,
    reserved BIGINT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT ck_stock_balance CHECK (sku_id > 0 AND physical >= 0 AND reserved BETWEEN 0 AND physical AND version >= 0)
) ENGINE=InnoDB;

CREATE TABLE inventory_reservation (
    order_id BIGINT PRIMARY KEY,
    buyer_id BIGINT NOT NULL,
    request_hash CHAR(64),
    creation_token CHAR(36) NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT ck_inventory_order CHECK (order_id > 0 AND buyer_id > 0),
    CONSTRAINT ck_inventory_state CHECK (state IN ('OPEN','RESERVED','RELEASED','SHIPPED','RETURNED'))
) ENGINE=InnoDB;

CREATE TABLE inventory_reservation_line (
    order_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL,
    quantity INT NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'RESERVED',
    PRIMARY KEY (order_id,sku_id),
    FOREIGN KEY (order_id) REFERENCES inventory_reservation(order_id),
    FOREIGN KEY (sku_id) REFERENCES inventory_stock(sku_id),
    CONSTRAINT ck_inventory_qty CHECK (quantity BETWEEN 1 AND 999),
    CONSTRAINT ck_inventory_line_state CHECK (state IN ('RESERVED','RELEASED','SHIPPED','RETURNED')),
    INDEX ix_reservation_sku_state (sku_id,state)
) ENGINE=InnoDB;

CREATE TABLE inventory_event (
    id CHAR(36) PRIMARY KEY,
    sku_id BIGINT NOT NULL,
    order_id BIGINT,
    kind VARCHAR(16) NOT NULL,
    stock_version BIGINT NOT NULL,
    before_physical BIGINT NOT NULL,
    before_reserved BIGINT NOT NULL,
    after_physical BIGINT NOT NULL,
    after_reserved BIGINT NOT NULL,
    reason VARCHAR(255) NOT NULL,
    actor_user_id BIGINT,
    trace_id CHAR(36) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (sku_id) REFERENCES inventory_stock(sku_id),
    FOREIGN KEY (order_id) REFERENCES inventory_reservation(order_id),
    CONSTRAINT ck_event_kind CHECK ((order_id IS NULL AND kind IN ('INITIALIZE','ADJUST')) OR
      (order_id IS NOT NULL AND kind IN ('RESERVE','RELEASE','SHIP','RETURN'))),
    CONSTRAINT ck_event_balance CHECK (stock_version >= 0 AND before_reserved BETWEEN 0 AND before_physical
      AND after_reserved BETWEEN 0 AND after_physical),
    UNIQUE KEY uk_inventory_event_version (sku_id,stock_version),
    UNIQUE KEY uk_inventory_event_order_kind (order_id,sku_id,kind)
) ENGINE=InnoDB;

CREATE TABLE inventory_command (
    command_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    order_id BIGINT NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    outcome JSON,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX ix_inventory_command_order (order_id,command_id)
) ENGINE=InnoDB;
