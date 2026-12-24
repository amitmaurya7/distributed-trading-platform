-- Only a strict HELD -> RELEASED cancellation records an accepted order.
-- Legacy releases and placement compensation (including missing holds) stay unproven.
ALTER TABLE share_reservations ADD COLUMN cancelled_order_id BIGINT,
    ADD CONSTRAINT chk_share_cancellation CHECK (
        cancelled_order_id IS NULL OR (cancelled_order_id > 0 AND state = 'RELEASED')
    );
CREATE UNIQUE INDEX uq_share_cancellation ON share_reservations(cancelled_order_id)
    WHERE cancelled_order_id IS NOT NULL;
