-- RefundSweep filters a small REQUESTED queue within accumulated refund history.
-- Explicit migration only. LOCK=NONE does not eliminate metadata lock waits.
ALTER TABLE trade_refund
    ADD INDEX ix_refund_state_order (state,order_id),
    ALGORITHM=INPLACE, LOCK=NONE;
