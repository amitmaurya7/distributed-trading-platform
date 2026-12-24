-- Historical placements are LIMIT BUY. Keep the original owner/key uniqueness across sides.
ALTER TABLE order_placements ADD COLUMN order_side VARCHAR(4) NOT NULL DEFAULT 'BUY'
    CHECK (order_side IN ('BUY','SELL'));

-- Portfolio owns inventory and share decisions, including fences for missing holdings.
ALTER TABLE holdings ADD COLUMN blocked_quantity NUMERIC(19,4) NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_holding_inventory CHECK
        (blocked_quantity >= 0 AND blocked_quantity <= quantity AND quantity < 'NaN'::numeric);

CREATE TABLE share_reservations (
    reference UUID PRIMARY KEY,
    owner_id BIGINT NOT NULL CHECK (owner_id > 0),
    account_id BIGINT NOT NULL CHECK (account_id > 0),
    instrument_id BIGINT NOT NULL CHECK (instrument_id > 0),
    quantity NUMERIC(19,4) NOT NULL CHECK (quantity > 0 AND quantity < 'NaN'::numeric),
    state VARCHAR(16) NOT NULL CHECK (state IN ('HELD','REJECTED','NOT_FOUND','RELEASED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_held_shares ON share_reservations(account_id,instrument_id) WHERE state='HELD';
