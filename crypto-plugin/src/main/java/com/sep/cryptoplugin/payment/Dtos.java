package com.sep.cryptoplugin.payment;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;

/** Poruke plugin-a: od/ka PSP Core-u (interni ugovor) i ka stranici kupca. */
public final class Dtos {

    private Dtos() {
    }

    // ---------- PSP Core -> plugin ----------

    /** merchantConfig i returnUrl iz ugovora se ne koriste: novcanik i stranicu odredjuje plugin. */
    public record InitiateRequest(
            UUID pspTransactionId,
            String merchantId,
            BigDecimal amount,
            String currency,
            Instant expiresAt) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record InitiateResponse(String status, String redirectUrl, String message) {

        static InitiateResponse pending(String url) {
            return new InitiateResponse("PENDING", url, null);
        }

        static InitiateResponse failed(String message) {
            return new InitiateResponse("FAILED", null, message);
        }
    }

    /** Povracaj celog iznosa placanja; idempotentno po pspTransactionId. */
    public record RefundRequest(UUID pspTransactionId, BigDecimal amount, String currency) {
    }

    /** status: COMPLETED (povracaj je potvrdjen na mrezi), PENDING (Core pita ponovo) ili REJECTED. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RefundResponse(String status, String reference, String message) {

        static RefundResponse rejected(String message) {
            return new RefundResponse("REJECTED", null, message);
        }
    }

    // ---------- plugin -> PSP Core ----------

    /**
     * Rezultat placanja. status: SUCCESS, FAILED, EXPIRED ili PENDING. Iznos i valuta su iz porudzbine (ne u BTC),
     * jer ih Core poredi sa svojom transakcijom; globalTransactionId je txid uplate na mrezi.
     */
    public record PaymentResult(
            UUID pspTransactionId,
            String status,
            BigDecimal amount,
            String currency,
            String globalTransactionId,
            Instant acquirerTimestamp,
            String responseCode) {
    }

    // ---------- stranica kupca ----------

    /** amountBtc je tekst sa 8 decimala, da ga pregledac ne bi zaokruzio. */
    public record PaymentView(
            String network,
            String address,
            String amountBtc,
            String qrCode,
            BigDecimal amount,
            String currency,
            BigDecimal exchangeRate,
            Instant rateLockedUntil,
            Instant serverTime,
            int requiredConfirmations,
            String status,
            List<DepositView> deposits) {
    }

    public record DepositView(String txid, String amountBtc, int confirmations, String status, String returnTxid) {
    }
}
