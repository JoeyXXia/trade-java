CREATE TABLE inventory_retry_audit (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    command_id CHAR(36) NOT NULL,
    actor_id BIGINT NOT NULL,
    attempts INT NOT NULL,
    trace_id CHAR(36) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX ix_inventory_retry_audit_command (command_id,id),
    FOREIGN KEY (command_id) REFERENCES inventory_saga_outbox(command_id),
    FOREIGN KEY (actor_id) REFERENCES app_user(id),
    CHECK (attempts > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
