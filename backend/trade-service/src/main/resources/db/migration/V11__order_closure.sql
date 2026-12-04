ALTER TABLE trade_order DROP CHECK ck_order_state;
ALTER TABLE trade_order ADD CONSTRAINT ck_order_state CHECK(state IN ('PENDING_PAYMENT','CLOSING','CLOSED','PAID'));
