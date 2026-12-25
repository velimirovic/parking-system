-- Jedno placanje se moze refundirati najvise jednom (ponovljen zahtev PSP-a vraca isti povracaj).
CREATE UNIQUE INDEX ux_bank_transaction_refund ON bank_transaction (payment_request_id) WHERE type = 'REFUND';
