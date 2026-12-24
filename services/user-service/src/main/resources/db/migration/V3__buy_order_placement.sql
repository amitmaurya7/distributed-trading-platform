-- Order Service. Existing rows have no verified placement owner or reservation snapshot.
ALTER TABLE orders ADD COLUMN owner_id BIGINT, ADD COLUMN reserved_amount NUMERIC(19,4);
CREATE INDEX idx_orders_owner_history ON orders (owner_id, created_at DESC, id DESC);

-- One namespace for the only supported operation, PLACE_LIMIT_BUY.
CREATE TABLE order_placements (
    reference UUID PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    request_key VARCHAR(100) NOT NULL,
    account_id BIGINT NOT NULL,
    instrument_id BIGINT NOT NULL,
    quantity NUMERIC(19,4) NOT NULL CHECK (quantity > 0),
    price NUMERIC(19,4) NOT NULL CHECK (price > 0),
    state VARCHAR(16) NOT NULL DEFAULT 'RESERVING'
        CHECK (state IN ('RESERVING','ACCEPTED','REJECTED','NOT_FOUND','RELEASING','RELEASED')),
    order_id BIGINT UNIQUE REFERENCES orders(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    retry_at TIMESTAMPTZ NOT NULL,
    UNIQUE (owner_id, request_key),
    CHECK ((state = 'ACCEPTED') = (order_id IS NOT NULL))
);
CREATE INDEX idx_placement_recovery ON order_placements (retry_at, reference)
    WHERE state IN ('RESERVING','RELEASING');

-- Account Service. Terminal denials and release fences must survive missing accounts.
CREATE TABLE wallet_reservations (
    reference UUID PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    amount NUMERIC(19,4) NOT NULL CHECK (amount > 0),
    state VARCHAR(16) NOT NULL CHECK (state IN ('HELD','REJECTED','NOT_FOUND','RELEASED'))
);
CREATE INDEX idx_held_reservations ON wallet_reservations (account_id) WHERE state = 'HELD';
