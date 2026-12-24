-- Local demo and tests only. All values are fictional, including those for familiar symbols.
INSERT INTO instruments (symbol, name, instrument_type, current_price, status)
SELECT demo.* FROM (VALUES
    ('RELIANCE', 'Reliance Industries', 'STOCK', 1450.1234, 'ACTIVE'),
    ('TCS', 'Tata Consultancy Services', 'STOCK', 3200.0000, 'ACTIVE'),
    ('INFY', 'Infosys', 'STOCK', NULL, 'ACTIVE'),
    ('HDFCBANK', 'HDFC Bank', 'STOCK', 1500.0000, 'SUSPENDED'),
    ('ICICIBANK', 'ICICI Bank', 'STOCK', 1100.0000, 'INACTIVE'),
    ('DEMO-ETF', 'Demo Bank Index', 'ETF', 250.0001, 'ACTIVE')
) AS demo(symbol, name, instrument_type, current_price, status)
WHERE NOT EXISTS (SELECT 1 FROM instruments i WHERE upper(i.symbol) = upper(demo.symbol))
ON CONFLICT (symbol) DO NOTHING;
