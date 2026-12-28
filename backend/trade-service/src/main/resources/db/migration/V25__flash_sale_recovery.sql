ALTER TABLE purchase_attempt
    DROP CHECK ck_attempt_workflow,
    ADD COLUMN allocation_held BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN recovery_next_at TIMESTAMP(6) NULL DEFAULT CURRENT_TIMESTAMP(6),
    ADD COLUMN recovery_token CHAR(36) NULL,
    ADD COLUMN recovery_until TIMESTAMP(6) NULL,
    ADD COLUMN recovery_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN recovery_error VARCHAR(64) NULL,
    ADD COLUMN release_decision VARCHAR(16) NULL,
    ADD COLUMN released_at TIMESTAMP(6) NULL,
    ADD INDEX ix_attempt_recovery (recovery_next_at,recovery_until,id);

-- V24 allocated one SQL slot with each committed ORDER_SUBMITTED; none was returned.
UPDATE purchase_attempt SET allocation_held=TRUE WHERE state='ORDER_SUBMITTED';

ALTER TABLE purchase_attempt
    ADD CONSTRAINT ck_attempt_recovery_lease CHECK (
        recovery_attempts>=0 AND ((recovery_token IS NULL AND recovery_until IS NULL)
        OR (recovery_token IS NOT NULL AND recovery_until IS NOT NULL))),
    ADD CONSTRAINT ck_attempt_shipping_pair CHECK ((receiver IS NULL AND address IS NULL)
        OR (receiver IS NOT NULL AND address IS NOT NULL)),
    ADD CONSTRAINT ck_attempt_allocation CHECK (allocation_held=FALSE
        OR (order_id IS NOT NULL AND state IN ('ORDER_SUBMITTED','RELEASING'))),
    ADD CONSTRAINT ck_attempt_workflow CHECK (
        (qualification_held=TRUE AND release_decision IS NULL AND released_at IS NULL AND (
            (state='PENDING_ADMISSION' AND receiver IS NULL AND order_id IS NULL AND failure_code IS NULL AND allocation_held=FALSE)
            OR (state='PREPARED' AND receiver IS NOT NULL AND order_id IS NULL AND failure_code IS NULL AND allocation_held=FALSE)
            OR (state='QUEUED' AND receiver IS NOT NULL AND order_id IS NULL AND failure_code IS NULL AND allocation_held=FALSE)
            OR (state='ORDER_SUBMITTED' AND receiver IS NOT NULL AND order_id IS NOT NULL AND failure_code IS NULL AND allocation_held=TRUE)
            OR (state='REJECTED' AND receiver IS NOT NULL AND order_id IS NULL AND failure_code IS NOT NULL AND allocation_held=FALSE)
            OR (state='RELEASING' AND failure_code IS NOT NULL)
        )) OR (state='RELEASED' AND qualification_held=FALSE AND allocation_held=FALSE
            AND failure_code IS NOT NULL AND release_decision IS NOT NULL AND release_decision IN ('RETURNED','CANCELED')
            AND released_at IS NOT NULL AND recovery_next_at IS NULL AND recovery_token IS NULL AND recovery_until IS NULL)
    );
