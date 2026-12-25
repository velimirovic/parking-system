-- Obavestenja o isteku parkinga i izvrsavanje refundacije.

-- ---------- refundacija (izvrsava je PSP istim nacinom placanja) ----------
ALTER TABLE payment_transaction
    ADD COLUMN refund_attempts        INT NOT NULL DEFAULT 0,
    ADD COLUMN refund_next_attempt_at TIMESTAMPTZ,
    ADD COLUMN refund_error           VARCHAR(200),
    ADD COLUMN refunded_at            TIMESTAMPTZ,
    DROP CONSTRAINT ck_payment_refund_status,
    -- FAILED: PSP je trajno odbio povracaj, potrebna je rucna obrada
    ADD CONSTRAINT ck_payment_refund_status
        CHECK (refund_status IS NULL OR refund_status IN ('REQUIRED', 'REFUNDED', 'FAILED'));

CREATE INDEX ix_payment_refund_due ON payment_transaction (refund_next_attempt_at)
    WHERE refund_status = 'REQUIRED';

-- ---------- obavestenja o isteku ----------
CREATE TABLE session_notification (
    id               UUID PRIMARY KEY,
    session_id       UUID         NOT NULL REFERENCES parking_session (id),
    user_id          UUID         NOT NULL REFERENCES app_user (id),
    status           VARCHAR(20)  NOT NULL,
    -- kada se salje i na koje vreme isteka se odnosi
    notify_at        TIMESTAMPTZ  NOT NULL,
    session_ends_at  TIMESTAMPTZ  NOT NULL,
    message          VARCHAR(300),
    sent_at          TIMESTAMPTZ,
    read_at          TIMESTAMPTZ,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_notification_status CHECK (status IN ('SCHEDULED', 'SENT', 'CANCELLED'))
);
-- najvise jedno zakazano obavestenje po sesiji: posle produzenja se pomera, ne dodaje
CREATE UNIQUE INDEX ux_notification_scheduled ON session_notification (session_id) WHERE status = 'SCHEDULED';
CREATE INDEX ix_notification_due ON session_notification (notify_at) WHERE status = 'SCHEDULED';
CREATE INDEX ix_notification_user ON session_notification (user_id, sent_at DESC) WHERE status = 'SENT';

-- sesije koje su vec aktivne u trenutku nadogradnje
INSERT INTO session_notification (id, session_id, user_id, status, notify_at, session_ends_at)
SELECT gen_random_uuid(), s.id, s.user_id, 'SCHEDULED',
       s.ends_at - make_interval(mins => u.notify_before_minutes), s.ends_at
FROM parking_session s JOIN app_user u ON u.id = s.user_id
WHERE s.status = 'ACTIVE' AND s.ends_at > now();
