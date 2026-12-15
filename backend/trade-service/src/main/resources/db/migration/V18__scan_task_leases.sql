CREATE TABLE scan_task_lease (
 task VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
 lease_until DATETIME(6),
 CHECK((token IS NULL AND lease_until IS NULL) OR (token IS NOT NULL AND lease_until IS NOT NULL))
);
-- Operational task definitions, not business/demo seed data. Explicit migration only.
INSERT INTO scan_task_lease(task) VALUES ('CLOSURE'),('REFUND'),('OUTBOX');
CREATE TABLE scan_task_run (
 token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 task VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 owner_id CHAR(36) CHARACTER SET ascii NOT NULL,
 outcome VARCHAR(16) NOT NULL DEFAULT 'RUNNING',
 started_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 finished_at TIMESTAMP(6),
 attempted INT NOT NULL DEFAULT 0,
 errors INT NOT NULL DEFAULT 0,
 counters_known BOOLEAN NOT NULL DEFAULT FALSE,
 failure_class VARCHAR(64),
 KEY ix_scan_history(task,started_at),
 FOREIGN KEY(task) REFERENCES scan_task_lease(task),
 CHECK(outcome IN ('RUNNING','COMPLETED','FAILED','EXPIRED')),
 CHECK(attempted>=0 AND errors>=0 AND errors<=attempted),
 CHECK((outcome='RUNNING' AND finished_at IS NULL) OR (outcome<>'RUNNING' AND finished_at IS NOT NULL))
);
