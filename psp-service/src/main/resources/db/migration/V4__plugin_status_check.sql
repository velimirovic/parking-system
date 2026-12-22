-- Specijalni slucaj 2: PSP Core sam proverava status placanja kod plugin-a kada rezultat ne stigne
-- (plugin ili Core nisu bili dostupni). Kolona sluzi i kao "zakup" reda, pa vise instanci PSP-a ne proverava
-- istu transakciju istovremeno (FOR UPDATE SKIP LOCKED).
ALTER TABLE psp_transaction
    ADD COLUMN last_plugin_check_at TIMESTAMPTZ,
    ADD COLUMN plugin_check_attempts INT NOT NULL DEFAULT 0;

CREATE INDEX ix_psp_transaction_open ON psp_transaction (status, last_plugin_check_at)
    WHERE status IN ('INIT', 'PENDING');
