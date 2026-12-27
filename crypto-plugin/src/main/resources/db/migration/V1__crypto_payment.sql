-- Crypto plugin: placanje jedne PSP transakcije na posebnoj Bitcoin testnet4 adresi.
CREATE TABLE crypto_payment (
    transaction_id        UUID PRIMARY KEY,                   -- PSP_TRANSACTION.id
    merchant_id           VARCHAR(32)    NOT NULL,            -- klijent PSP-a (MRC-...), bira granu novcanika
    amount                NUMERIC(19, 2) NOT NULL,            -- iznos i valuta porudzbine
    currency              VARCHAR(3)     NOT NULL,
    exchange_rate         NUMERIC(24, 8) NOT NULL,            -- cena 1 BTC u valuti porudzbine, zakljucana
    amount_sats           BIGINT         NOT NULL CHECK (amount_sats > 0),
    key_index             INT            NOT NULL,            -- m/84'/1'/{klijent}'/0/{key_index}
    address               VARCHAR(90)    NOT NULL UNIQUE,     -- jedna adresa = jedno placanje
    rate_locked_until     TIMESTAMPTZ    NOT NULL,
    status                VARCHAR(16)    NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'DECLINED', 'EXPIRED')),
    created_at            TIMESTAMPTZ    NOT NULL,
    updated_at            TIMESTAMPTZ    NOT NULL,
    version               BIGINT         NOT NULL
);
