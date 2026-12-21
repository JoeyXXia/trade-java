ALTER TABLE inventory_saga_outbox ADD COLUMN trace_id CHAR(36) NULL;

UPDATE inventory_saga_outbox SET trace_id = UUID() WHERE trace_id IS NULL;

ALTER TABLE inventory_saga_outbox MODIFY COLUMN trace_id CHAR(36) NOT NULL;
