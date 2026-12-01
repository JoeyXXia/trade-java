CREATE TABLE coupon_campaign (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 title VARCHAR(128) NOT NULL,
 threshold_cents BIGINT NOT NULL,
 discount_cents BIGINT NOT NULL,
 supply INT NOT NULL,
 issued INT NOT NULL DEFAULT 0,
 expires_at TIMESTAMP(6) NOT NULL,
 created_by BIGINT NOT NULL,
 CONSTRAINT ck_coupon_money CHECK (threshold_cents>0 AND discount_cents>0 AND discount_cents<=threshold_cents),
 CONSTRAINT ck_coupon_supply CHECK (supply BETWEEN 1 AND 1000000 AND issued BETWEEN 0 AND supply),
 FOREIGN KEY(created_by) REFERENCES app_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
CREATE TABLE coupon_claim (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 campaign_id BIGINT NOT NULL,
 buyer_id BIGINT NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE',
 reserved_order BIGINT NULL,
 UNIQUE(campaign_id,buyer_id),
 UNIQUE(reserved_order),
 CONSTRAINT ck_coupon_state CHECK ((state='AVAILABLE' AND reserved_order IS NULL) OR (state='RESERVED' AND reserved_order IS NOT NULL AND reserved_order>0)),
 FOREIGN KEY(campaign_id) REFERENCES coupon_campaign(id),
 FOREIGN KEY(buyer_id) REFERENCES app_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
CREATE TABLE price_snapshot (
 order_id BIGINT PRIMARY KEY,
 buyer_id BIGINT NOT NULL,
 coupon_claim_id BIGINT NULL,
 request_hash CHAR(64) NOT NULL,
 subtotal_cents BIGINT NOT NULL,
 discount_cents BIGINT NOT NULL,
 shipping_cents BIGINT NOT NULL,
 payable_cents BIGINT NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 CONSTRAINT ck_price_snapshot CHECK (order_id>0 AND subtotal_cents>0 AND discount_cents BETWEEN 0 AND subtotal_cents AND shipping_cents=1000 AND payable_cents>0 AND payable_cents-shipping_cents=subtotal_cents-discount_cents),
 FOREIGN KEY(buyer_id) REFERENCES app_user(id),
 FOREIGN KEY(coupon_claim_id) REFERENCES coupon_claim(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
CREATE TABLE price_snapshot_line (
 order_id BIGINT NOT NULL,
 sku_id BIGINT NOT NULL,
 sku_name VARCHAR(128) NOT NULL,
 unit_price_cents BIGINT NOT NULL,
 quantity INT NOT NULL,
 product_version BIGINT NOT NULL,
 PRIMARY KEY(order_id,sku_id),
 CONSTRAINT ck_price_line CHECK(unit_price_cents>0 AND quantity BETWEEN 1 AND 999 AND product_version>=0),
 FOREIGN KEY(order_id) REFERENCES price_snapshot(order_id),
 FOREIGN KEY(sku_id) REFERENCES catalog_sku(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
