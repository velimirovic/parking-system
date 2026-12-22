-- Produzenje parking sesije (nova platna transakcija povezana sa postojecom sesijom).

-- Produzenje kupuje period [period_starts_at, period_starts_at + duration_minutes]: period_starts_at je kraj
-- sesije u trenutku kada je produzenje zatrazeno. Po njemu se racuna cena i proverava da u medjuvremenu
-- nije primenjeno drugo produzenje.
ALTER TABLE payment_transaction
    ADD COLUMN period_starts_at TIMESTAMPTZ,
    ADD CONSTRAINT ck_payment_extension_period
        CHECK (purpose <> 'EXTENSION' OR period_starts_at IS NOT NULL);

-- Specijalni slucaj 6: najvise jedno otvoreno produzenje po sesiji. Servis zakljucava red sesije i proverava
-- otvorena produzenja, a ovaj indeks je garancija na nivou baze (i za vise instanci parking servisa).
CREATE UNIQUE INDEX ux_payment_open_extension ON payment_transaction (session_id)
    WHERE purpose = 'EXTENSION' AND status IN ('INIT', 'PENDING');

ALTER TABLE session_status_log ALTER COLUMN note TYPE VARCHAR(300);
