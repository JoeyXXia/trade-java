CREATE TABLE catalog_cache_repair (
    id CHAR(36) NOT NULL PRIMARY KEY,
    product_id BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX ix_cache_repair_created (created_at,id),
    CONSTRAINT fk_cache_repair_product FOREIGN KEY (product_id) REFERENCES catalog_product(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
