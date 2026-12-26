-- Povracaj uplate na adresu posiljaoca. Potpisana transakcija se cuva PRE slanja: ponavlja se uvek ista
-- transakcija, a mreza isti izlaz prima samo jednom, pa se novac ne moze vratiti dvaput.
ALTER TABLE crypto_deposit DROP CONSTRAINT crypto_deposit_status_check;
ALTER TABLE crypto_deposit ADD CONSTRAINT crypto_deposit_status_check CHECK (status IN
    ('SEEN', 'ACCEPTED', 'RETURN_DUE', 'RETURNING', 'RETURNED', 'RETURN_FAILED'));
ALTER TABLE crypto_deposit
    ADD COLUMN return_txid    VARCHAR(64),
    ADD COLUMN return_raw_tx  TEXT,
    ADD COLUMN next_return_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN returned_at    TIMESTAMPTZ;
CREATE INDEX ix_crypto_deposit_return ON crypto_deposit (next_return_at) WHERE status IN ('RETURN_DUE', 'RETURNING');
