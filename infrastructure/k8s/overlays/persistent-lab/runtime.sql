-- Run as the schema owner only after successful User Flyway migration.
-- No default grants on future tables, DDL, DELETE, TRUNCATE or history writes.
BEGIN;
GRANT USAGE ON SCHEMA public TO dtp_app;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO dtp_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO dtp_app;
GRANT INSERT, UPDATE ON users, accounts, holdings, orders, trades, order_placements,
    wallet_reservations, share_reservations, match_claims, settlements, domain_outbox TO dtp_app;
GRANT INSERT ON wallet_transactions, residual_releases, cash_captures, inventory_transfers,
    cash_payouts, order_fills, audit_inbox, trading_event_audit TO dtp_app;
COMMIT;
