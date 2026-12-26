-- Uplate vidjene na adresi placanja i slanje rezultata PSP Core-u.
CREATE TABLE crypto_deposit (
    id              UUID PRIMARY KEY,
    transaction_id  UUID        NOT NULL REFERENCES crypto_payment (transaction_id),
    txid            VARCHAR(64) NOT NULL,       -- identifikator transakcije na mrezi
    vout            INT         NOT NULL,
    amount_sats     BIGINT      NOT NULL,
    sender_address  VARCHAR(90),                -- adresa za povracaj
    first_seen_at   TIMESTAMPTZ NOT NULL,       -- odlucuje da li je uplata stigla u roku
    confirmations   INT         NOT NULL,
    status          VARCHAR(16) NOT NULL CHECK (status IN ('SEEN', 'ACCEPTED', 'RETURN_DUE')),
    CONSTRAINT ux_crypto_deposit_output UNIQUE (txid, vout)
);
CREATE INDEX ix_crypto_deposit_payment ON crypto_deposit (transaction_id);

ALTER TABLE crypto_payment
    ADD COLUMN global_transaction_id VARCHAR(64),   -- txid prihvacene uplate
    ADD COLUMN acquirer_timestamp    TIMESTAMPTZ,   -- trenutak kada je uplata prvi put vidjena na mrezi
    ADD COLUMN response_code         VARCHAR(20),
    ADD COLUMN next_check_at         TIMESTAMPTZ,
    ADD COLUMN core_notified_at      TIMESTAMPTZ,
    ADD COLUMN core_attempts         INT NOT NULL DEFAULT 0,
    ADD COLUMN next_core_attempt_at  TIMESTAMPTZ;

CREATE INDEX ix_crypto_payment_check ON crypto_payment (next_check_at) WHERE next_check_at IS NOT NULL;
CREATE INDEX ix_crypto_payment_core ON crypto_payment (next_core_attempt_at) WHERE next_core_attempt_at IS NOT NULL;
