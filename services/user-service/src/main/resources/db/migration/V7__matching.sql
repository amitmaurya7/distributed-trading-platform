-- Order owns the immutable execution terms and recovery deadline.
CREATE TABLE match_claims (
    execution_id UUID PRIMARY KEY,
    buy_order_id BIGINT NOT NULL UNIQUE REFERENCES orders(id),
    sell_order_id BIGINT NOT NULL UNIQUE REFERENCES orders(id),
    buy_reference UUID NOT NULL UNIQUE REFERENCES order_placements(reference),
    sell_reference UUID NOT NULL UNIQUE REFERENCES order_placements(reference),
    instrument_id BIGINT NOT NULL REFERENCES instruments(id),
    quantity NUMERIC(19,4) NOT NULL CHECK (quantity > 0 AND quantity < 'NaN'::numeric),
    price NUMERIC(19,4) NOT NULL CHECK (price > 0 AND price < 'NaN'::numeric),
    retry_at TIMESTAMPTZ,
    confirmed_at TIMESTAMPTZ,
    CHECK (buy_order_id <> sell_order_id AND buy_reference <> sell_reference),
    CHECK ((retry_at IS NULL) = (confirmed_at IS NOT NULL)),
    UNIQUE (execution_id, buy_order_id, sell_order_id, instrument_id, quantity, price)
);
CREATE INDEX match_due ON match_claims(retry_at,execution_id) WHERE confirmed_at IS NULL;
CREATE INDEX pending_book ON orders(order_side, instrument_id, quantity, price, created_at, id)
    WHERE order_type='LIMIT' AND status='PENDING' AND filled_quantity=0;

-- Matching owns trades. Historical rows remain readable without invented identities.
ALTER TABLE trades ADD COLUMN execution_id UUID UNIQUE,
    ADD CONSTRAINT trade_terms FOREIGN KEY
        (execution_id,buy_order_id,sell_order_id,instrument_id,quantity,price)
        REFERENCES match_claims(execution_id,buy_order_id,sell_order_id,instrument_id,quantity,price),
    ADD CONSTRAINT exact_execution CHECK (execution_id IS NULL OR total_amount=quantity*price);
CREATE UNIQUE INDEX executed_buy ON trades(buy_order_id) WHERE execution_id IS NOT NULL;
CREATE UNIQUE INDEX executed_sell ON trades(sell_order_id) WHERE execution_id IS NOT NULL;

-- Narrow read contracts for Order. No mutation of another service's aggregates.
CREATE VIEW execution_evidence AS
    SELECT id,execution_id,buy_order_id,sell_order_id,instrument_id,quantity,price,total_amount,executed_at
    FROM trades;
CREATE VIEW matchable_stock AS
    SELECT id FROM instruments WHERE instrument_type='STOCK' AND status='ACTIVE';
CREATE VIEW matchable_account AS
    SELECT id,user_id FROM accounts WHERE status='ACTIVE';
CREATE VIEW held_cash AS
    SELECT reference,owner_id,account_id,amount FROM wallet_reservations WHERE state='HELD';
CREATE VIEW held_inventory AS
    SELECT reference,owner_id,account_id,instrument_id,quantity FROM share_reservations WHERE state='HELD';

CREATE VIEW eligible_limits AS
    SELECT o.id,o.owner_id,o.account_id,o.instrument_id,o.quantity,o.price,o.created_at,
           o.order_side,o.reserved_amount,p.reference
    FROM orders o
    JOIN order_placements p ON p.order_id=o.id AND p.state='ACCEPTED'
        AND p.owner_id=o.owner_id AND p.account_id=o.account_id AND p.instrument_id=o.instrument_id
        AND p.order_side=o.order_side AND p.price=o.price AND p.quantity=o.quantity
    JOIN matchable_account a ON a.id=o.account_id AND a.user_id=o.owner_id
    JOIN matchable_stock i ON i.id=o.instrument_id
    WHERE o.status='PENDING' AND o.order_type='LIMIT' AND o.filled_quantity=0
        AND o.price < 'NaN'::numeric AND o.quantity < 'NaN'::numeric
        AND NOT EXISTS (SELECT FROM execution_evidence t WHERE t.buy_order_id=o.id OR t.sell_order_id=o.id);
