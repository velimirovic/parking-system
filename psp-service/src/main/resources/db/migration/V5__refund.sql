-- Refundacija: povracaj celog iznosa istim nacinom placanja, preko plugin-a kojim je placeno.
-- Zahtev se prvo upise, a zatim ga RefundDispatcher salje plugin-u dok ne dobije konacan odgovor.
CREATE TABLE refund (
    id                 UUID PRIMARY KEY,
    -- jedna transakcija se moze refundirati najvise jednom
    transaction_id     UUID           NOT NULL REFERENCES psp_transaction (id),
    amount             NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    currency           VARCHAR(3)     NOT NULL,
    reason             VARCHAR(200),
    status             VARCHAR(16)    NOT NULL CHECK (status IN ('PENDING', 'COMPLETED', 'REJECTED')),
    -- oznaka povracaja u spoljnom sistemu (banka, PayPal...)
    external_reference VARCHAR(100),
    failure_reason     VARCHAR(200),
    attempt_count      INT            NOT NULL DEFAULT 0,
    next_attempt_at    TIMESTAMPTZ,
    completed_at       TIMESTAMPTZ,
    created_at         TIMESTAMPTZ    NOT NULL,
    updated_at         TIMESTAMPTZ    NOT NULL,
    CONSTRAINT ux_refund_transaction UNIQUE (transaction_id)
);
CREATE INDEX ix_refund_pending ON refund (next_attempt_at) WHERE status = 'PENDING';
