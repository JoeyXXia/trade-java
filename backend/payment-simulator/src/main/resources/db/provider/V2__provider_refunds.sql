CREATE TABLE provider_refund (
 id VARCHAR(64) PRIMARY KEY, intent_id VARCHAR(64) NOT NULL UNIQUE,
 payment_id CHAR(36) NOT NULL UNIQUE, amount_cents BIGINT NOT NULL,
 event_payload TEXT NOT NULL,
 CONSTRAINT ck_provider_refund CHECK(amount_cents>0 AND JSON_VALID(event_payload)),
 FOREIGN KEY(intent_id) REFERENCES provider_intent(id),
 FOREIGN KEY(payment_id) REFERENCES provider_payment(payment_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
