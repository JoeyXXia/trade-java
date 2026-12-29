ALTER TABLE flash_sale_activity
    ADD COLUMN admission_phase VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    ADD COLUMN rebuild_epoch CHAR(36) NULL,
    ADD COLUMN rebuild_previous_epoch CHAR(36) NULL,
    ADD COLUMN rebuild_remaining INT NULL,
    ADD COLUMN rebuild_started_at TIMESTAMP(6) NULL,
    ADD COLUMN rebuild_completed_at TIMESTAMP(6) NULL,
    ADD CONSTRAINT ck_flash_rebuild CHECK (
        admission_phase IN ('OPEN','PAUSED','INSTALLING','INSTALLED')
        AND (rebuild_remaining IS NULL OR rebuild_remaining BETWEEN 0 AND total_quantity)
        AND (admission_phase NOT IN ('INSTALLING','INSTALLED') OR
             (rebuild_epoch IS NOT NULL AND rebuild_previous_epoch IS NOT NULL
              AND rebuild_remaining IS NOT NULL AND rebuild_started_at IS NOT NULL)));

-- Retirement is a different receipt from returning a token in the old Redis ledger.
-- Keep the historical CHECKs intact except the explicit release-decision alternatives.
ALTER TABLE purchase_attempt
    DROP CHECK ck_attempt_workflow,
    ADD COLUMN retired_by_epoch CHAR(36) NULL,
    ADD CONSTRAINT ck_attempt_retirement CHECK (
        (retired_by_epoch IS NULL AND (release_decision IS NULL OR release_decision<>'EPOCH_RETIRED'))
        OR (retired_by_epoch IS NOT NULL AND state='RELEASED' AND release_decision IS NOT NULL
            AND release_decision='EPOCH_RETIRED')),
    ADD CONSTRAINT ck_attempt_workflow CHECK (
        (qualification_held=TRUE AND release_decision IS NULL AND released_at IS NULL AND (
            (state='PENDING_ADMISSION' AND receiver IS NULL AND order_id IS NULL AND failure_code IS NULL AND allocation_held=FALSE)
            OR (state='PREPARED' AND receiver IS NOT NULL AND order_id IS NULL AND failure_code IS NULL AND allocation_held=FALSE)
            OR (state='QUEUED' AND receiver IS NOT NULL AND order_id IS NULL AND failure_code IS NULL AND allocation_held=FALSE)
            OR (state='ORDER_SUBMITTED' AND receiver IS NOT NULL AND order_id IS NOT NULL AND failure_code IS NULL AND allocation_held=TRUE)
            OR (state='REJECTED' AND receiver IS NOT NULL AND order_id IS NULL AND failure_code IS NOT NULL AND allocation_held=FALSE)
            OR (state='RELEASING' AND failure_code IS NOT NULL)
        )) OR (state='RELEASED' AND qualification_held=FALSE AND allocation_held=FALSE
            AND failure_code IS NOT NULL AND release_decision IS NOT NULL
            AND release_decision IN ('RETURNED','CANCELED','EPOCH_RETIRED')
            AND released_at IS NOT NULL AND recovery_next_at IS NULL AND recovery_token IS NULL AND recovery_until IS NULL));

CREATE TABLE flash_sale_rebuild_audit (
    epoch CHAR(36) PRIMARY KEY,
    activity_id BIGINT NOT NULL,
    previous_epoch CHAR(36) NOT NULL,
    actor_id BIGINT NOT NULL,
    remaining_quantity INT NOT NULL,
    retained_quantity INT NOT NULL,
    retired_attempts INT NOT NULL,
    started_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    installed_at TIMESTAMP(6) NULL,
    completed_at TIMESTAMP(6) NULL,
    FOREIGN KEY(activity_id) REFERENCES flash_sale_activity(id),
    CHECK (remaining_quantity>=0 AND retained_quantity>=0 AND retired_attempts>=0)
);
