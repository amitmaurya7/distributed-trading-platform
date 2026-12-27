-- A delayed placement compensation must not release either side of an execution.
-- A constant state in both foreign keys also protects a claim during crash recovery.
-- DTP-012 must evolve these constraints as part of atomic settlement.
ALTER TABLE wallet_reservations ADD CONSTRAINT wallet_hold_identity UNIQUE(reference,state);
ALTER TABLE share_reservations ADD CONSTRAINT share_hold_identity UNIQUE(reference,state);
ALTER TABLE match_claims
    ADD COLUMN required_state VARCHAR(16) NOT NULL DEFAULT 'HELD' CHECK (required_state='HELD'),
    ADD CONSTRAINT claimed_cash_held FOREIGN KEY (buy_reference,required_state)
        REFERENCES wallet_reservations(reference,state),
    ADD CONSTRAINT claimed_inventory_held FOREIGN KEY (sell_reference,required_state)
        REFERENCES share_reservations(reference,state);

-- Preserve legacy trades but close the nullable legacy path for new inserts.
ALTER TABLE trades ADD CONSTRAINT new_trade_requires_claim CHECK (execution_id IS NOT NULL) NOT VALID;
