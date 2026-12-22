-- Legacy references can repeat. Only entries carrying a balance snapshot are replayable.
ALTER TABLE wallet_transactions
    ADD COLUMN balance_after NUMERIC(19,4),
    ADD CONSTRAINT chk_wallet_outcome CHECK (
        balance_after IS NULL OR
        (balance_after >= 0 AND reference_id IS NOT NULL AND status = 'COMPLETED')
    );

CREATE UNIQUE INDEX uq_wallet_outcome
    ON wallet_transactions (account_id, transaction_type, reference_id)
    WHERE balance_after IS NOT NULL;

CREATE INDEX idx_wallet_history ON wallet_transactions (account_id, created_at DESC, id DESC);
