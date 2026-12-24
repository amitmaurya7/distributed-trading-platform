-- Only CANCELLING rows need retries. A null deadline in that state means manual review.
ALTER TABLE orders ADD COLUMN cancel_retry_at TIMESTAMPTZ,
                 ADD COLUMN cancel_attempts INTEGER NOT NULL DEFAULT 0;
CREATE INDEX idx_orders_cancel_due ON orders (cancel_retry_at, id)
    WHERE status = 'CANCELLING' AND cancel_retry_at IS NOT NULL;
