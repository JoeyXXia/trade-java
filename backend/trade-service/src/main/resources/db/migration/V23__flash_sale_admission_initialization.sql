-- A committed one-shot claim prevents a lost Redis ledger from being refilled.
ALTER TABLE flash_sale_activity
    ADD COLUMN redis_initialization_started BOOLEAN NOT NULL DEFAULT FALSE;
