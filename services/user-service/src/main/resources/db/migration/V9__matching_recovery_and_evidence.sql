-- A delivery lease never expires an execution. Exhausted claims retain both holds.
ALTER TABLE match_claims ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 8);
ALTER TABLE trades ADD COLUMN settlement_status VARCHAR(16);
UPDATE trades SET settlement_status='PENDING' WHERE execution_id IS NOT NULL;
ALTER TABLE trades ALTER COLUMN settlement_status SET DEFAULT 'PENDING',
    ADD CONSTRAINT pending_execution CHECK (execution_id IS NULL OR settlement_status IS NOT DISTINCT FROM 'PENDING');
CREATE OR REPLACE VIEW execution_evidence AS
    SELECT id,execution_id,buy_order_id,sell_order_id,instrument_id,quantity,price,total_amount,executed_at,
           settlement_status FROM trades;

-- Preserve the original placement snapshots, including identity, reservation and limit.
-- Recovery may update only its own metadata on match_claims.
CREATE FUNCTION protect_execution() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Execution evidence is immutable' USING ERRCODE='23514';
END $$;
CREATE TRIGGER immutable_claim BEFORE DELETE OR UPDATE OF
    execution_id,buy_order_id,sell_order_id,buy_reference,sell_reference,instrument_id,quantity,price
    ON match_claims FOR EACH ROW EXECUTE FUNCTION protect_execution();
CREATE TRIGGER immutable_trade BEFORE DELETE OR UPDATE ON trades
    FOR EACH ROW WHEN (OLD.execution_id IS NOT NULL) EXECUTE FUNCTION protect_execution();
CREATE FUNCTION protect_matched_placement() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT FROM match_claims WHERE buy_reference=OLD.reference OR sell_reference=OLD.reference) THEN
        RAISE EXCEPTION 'Matched placement is immutable' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER immutable_matched_placement BEFORE UPDATE ON order_placements
    FOR EACH ROW WHEN (OLD.state='ACCEPTED') EXECUTE FUNCTION protect_matched_placement();

-- Derived from the same frozen placement terms used to authorize the holds.
CREATE VIEW settlement_terms AS
    SELECT c.execution_id,c.buy_reference,c.sell_reference,b.owner_id AS buyer_id,b.account_id AS buyer_account,
           s.owner_id AS seller_id,s.account_id AS seller_account,b.quantity*b.price AS reserved_cash,
           s.quantity AS reserved_shares,c.instrument_id,c.quantity,c.price,t.total_amount,
           b.quantity*b.price-t.total_amount AS price_improvement,t.settlement_status
    FROM match_claims c JOIN order_placements b ON b.reference=c.buy_reference
        JOIN order_placements s ON s.reference=c.sell_reference
        JOIN trades t USING(execution_id)
    WHERE c.confirmed_at IS NOT NULL;
