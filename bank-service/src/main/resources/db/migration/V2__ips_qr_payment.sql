-- Plaćanje IPS QR kodom (specifikacija, "2. Plaćanje QR kodom") i mobilna aplikacija banke kupca.

-- ---------- Zahtev za plaćanje: kartica ili QR ----------
-- Tok je isti kao kod kartice; razlikuje se samo korak 4 (forma za karticu ili prikaz QR koda).
ALTER TABLE payment_request
    ADD COLUMN method           VARCHAR(8)     NOT NULL DEFAULT 'CARD' CHECK (method IN ('CARD', 'QR')),
    -- NBS IPS podržava samo RSD: iznos se preračunava po kursu banke i kurs se zaključava u trenutku kreiranja
    ADD COLUMN qr_amount_rsd    NUMERIC(19, 2),
    ADD COLUMN qr_exchange_rate NUMERIC(19, 6),
    -- poziv na broj (model 97) iz polja RO - po njemu banka povezuje uplatu sa zahtevom
    ADD COLUMN qr_reference     VARCHAR(25)    UNIQUE,
    -- tačan sadržaj QR koda (K:PR|V:01|C:1|R:...|N:...|I:RSD...|SF:221|S:...|RO:97...)
    ADD COLUMN qr_payload       TEXT,
    ADD CONSTRAINT chk_payment_request_qr CHECK (
        method = 'CARD' OR (qr_amount_rsd > 0 AND qr_exchange_rate > 0
                            AND qr_reference IS NOT NULL AND qr_payload IS NOT NULL));

-- ---------- Kursna lista: izvor kursa ----------
ALTER TABLE exchange_rate
    ADD COLUMN source VARCHAR(64) NOT NULL DEFAULT 'pocetna kursna lista';

-- ---------- Prijava u mobilnu aplikaciju (PCI DSS 8.3.4 - zaključavanje naloga) ----------
ALTER TABLE bank_customer
    ADD COLUMN failed_login_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN locked_until          TIMESTAMPTZ;

-- Sesije mobilne aplikacije. Čuva se samo SHA-256 tokena, a sesija ističe posle 15 min neaktivnosti
-- (PCI DSS 8.2.8) i najkasnije 12 h od prijave.
CREATE TABLE mobile_session (
    id           UUID PRIMARY KEY,
    token_hash   VARCHAR(64)  NOT NULL UNIQUE,
    customer_id  UUID         NOT NULL REFERENCES bank_customer (id),
    created_at   TIMESTAMPTZ  NOT NULL,
    last_used_at TIMESTAMPTZ  NOT NULL,
    expires_at   TIMESTAMPTZ  NOT NULL,
    revoked_at   TIMESTAMPTZ
);
CREATE INDEX ix_mobile_session_customer ON mobile_session (customer_id);

CREATE INDEX ix_bank_transaction_payer ON bank_transaction (payer_account_id, created_at DESC);
