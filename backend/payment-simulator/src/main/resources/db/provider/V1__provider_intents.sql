CREATE TABLE provider_intent (
 id VARCHAR(64) PRIMARY KEY,
 order_id BIGINT NULL UNIQUE,
 amount_cents BIGINT NULL,
 currency CHAR(3) NULL,
 state VARCHAR(16) NOT NULL,
 creation_token CHAR(36) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 CONSTRAINT ck_provider_state CHECK (state IN ('OPEN','PAID','CLOSED')),
 CONSTRAINT ck_provider_details CHECK (
  (order_id IS NOT NULL AND order_id>0 AND amount_cents IS NOT NULL AND amount_cents>0 AND currency IS NOT NULL AND currency='CNY')
  OR (state='CLOSED' AND order_id IS NULL AND amount_cents IS NULL AND currency IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
CREATE TABLE provider_payment (
 intent_id VARCHAR(64) PRIMARY KEY,
 payment_id CHAR(36) NOT NULL UNIQUE,
 event_payload TEXT NOT NULL,
 CONSTRAINT ck_provider_payload CHECK(JSON_VALID(event_payload)),
 FOREIGN KEY(intent_id) REFERENCES provider_intent(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
CREATE TABLE provider_request_nonce (
 nonce CHAR(36) PRIMARY KEY,
 expires_epoch BIGINT NOT NULL,
 CONSTRAINT ck_nonce_expiry CHECK(expires_epoch>0),
 INDEX ix_nonce_expiry(expires_epoch)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
