ALTER TABLE inventory_reservation
    ADD COLUMN operation_version BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_inventory_operation_version CHECK (operation_version >= 0);

-- V1 recorded successful commands without advancing the reservation row.
UPDATE inventory_reservation AS reservation
JOIN (
    SELECT order_id, MAX(CAST(outcome->>'$.operationVersion' AS SIGNED)) AS last_version
    FROM inventory_command
    WHERE outcome->>'$.eventType' IN ('INVENTORY_RESERVED','INVENTORY_RELEASED')
    GROUP BY order_id
) AS committed ON committed.order_id = reservation.order_id
SET reservation.operation_version = committed.last_version;
