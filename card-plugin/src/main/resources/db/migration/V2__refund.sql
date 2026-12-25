-- Povracaj placanja koje je ovaj plugin naplatio. refund_reference = GLOBAL_TRANSACTION_ID povracaja u banci;
-- popunjeno polje znaci da je novac vracen, pa ponovljen zahtev Core-a ne ide ponovo u banku.
ALTER TABLE card_payment
    ADD COLUMN refund_reference VARCHAR(40),
    ADD COLUMN refunded_at      TIMESTAMPTZ;
