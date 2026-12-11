-- Explicit migration before enabling relay. No event has been published before Day23.
ALTER TABLE trade_order ADD COLUMN event_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE trade_outbox
 ADD COLUMN aggregate_version BIGINT NULL,
 ADD COLUMN attempts INT NOT NULL DEFAULT 0,
 ADD COLUMN next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 ADD COLUMN lease_token CHAR(36) NULL,
 ADD COLUMN lease_until DATETIME(6) NULL,
 ADD COLUMN sent_at DATETIME(6) NULL,
 ADD COLUMN last_error VARCHAR(64) NULL;

-- Historical unsent rows receive a deterministic sequence, not a claimed historic commit order.
-- The windowed derived table is materialized by MySQL; no extra temporary-table privilege.
UPDATE /*+ NO_MERGE(v) */ trade_outbox e JOIN (
 SELECT event_id, ROW_NUMBER() OVER (PARTITION BY order_id ORDER BY created_at,event_id) AS event_version
 FROM trade_outbox
) v ON v.event_id=e.event_id
 SET e.aggregate_version=v.event_version,
 e.payload=JSON_SET(e.payload,'$.aggregateId',CAST(e.order_id AS CHAR),
   '$.aggregateType','ORDER','$.version',v.event_version);
UPDATE trade_order o JOIN (SELECT order_id,MAX(aggregate_version) AS v FROM trade_outbox GROUP BY order_id) e ON e.order_id=o.id
 SET o.event_version=e.v;
ALTER TABLE trade_outbox MODIFY aggregate_version BIGINT NOT NULL,
 ADD UNIQUE KEY uq_outbox_order_version(order_id,aggregate_version),
 ADD KEY ix_outbox_due(state,next_attempt_at,created_at,event_id),
 ADD KEY ix_outbox_lease(state,lease_until,created_at,event_id),
 DROP CHECK ck_outbox_kind,
 ADD CONSTRAINT ck_outbox_kind CHECK(event_type IN ('ORDER_CREATED','ORDER_PAID','REFUND_SUCCEEDED','ORDER_SHIPPED','ORDER_DELIVERED','ORDER_RETURNED') AND schema_version=1),
 ADD CONSTRAINT ck_outbox_version CHECK(aggregate_version>0 AND attempts>=0),
 ADD CONSTRAINT ck_outbox_delivery CHECK(
   (state='PENDING' AND lease_token IS NULL AND lease_until IS NULL AND sent_at IS NULL) OR
   (state='SENDING' AND lease_token IS NOT NULL AND lease_until IS NOT NULL AND sent_at IS NULL) OR
   (state='SENT' AND lease_token IS NULL AND lease_until IS NULL AND sent_at IS NOT NULL));
