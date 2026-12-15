CREATE TABLE notification_progress (
 consumer VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 order_id BIGINT NOT NULL,
 last_version BIGINT NOT NULL DEFAULT 0,
 PRIMARY KEY(consumer,order_id),
 CHECK(last_version>=0)
);
-- Bootstrap only from successful Inbox entries that still have the original local Outbox.
INSERT INTO notification_progress(consumer,order_id,last_version)
SELECT i.consumer,o.order_id,MAX(o.aggregate_version)
FROM notification_inbox i JOIN trade_outbox o ON o.event_id=i.event_id
GROUP BY i.consumer,o.order_id;
CREATE TABLE notification_failure (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 topic VARCHAR(127) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 broker VARCHAR(127) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 queue_id INT NOT NULL,
 queue_offset BIGINT NOT NULL,
 message_key VARCHAR(128),
 body MEDIUMBLOB,
 body_hash CHAR(64) CHARACTER SET ascii NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'RETRY',
 attempts INT NOT NULL DEFAULT 1,
 replay_count INT NOT NULL DEFAULT 0,
 next_attempt_at DATETIME(6) NOT NULL,
 lease_token CHAR(36) CHARACTER SET ascii,
 lease_until DATETIME(6),
 last_error VARCHAR(64) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_failure_origin(topic,broker,queue_id,queue_offset),
 KEY ix_failure_due(state,next_attempt_at),
 CHECK(state IN ('RETRY','PROCESSING','DEAD','DONE')),
 CHECK(attempts>=0 AND attempts<=3 AND replay_count>=0 AND replay_count<=3),
 CHECK((state='PROCESSING' AND lease_token IS NOT NULL AND lease_until IS NOT NULL)
    OR (state<>'PROCESSING' AND lease_token IS NULL AND lease_until IS NULL))
);
CREATE TABLE notification_replay_audit (
 request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 failure_id BIGINT NOT NULL,
 actor_id BIGINT NOT NULL,
 reason VARCHAR(200) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(failure_id) REFERENCES notification_failure(id),
 FOREIGN KEY(actor_id) REFERENCES app_user(id)
);
