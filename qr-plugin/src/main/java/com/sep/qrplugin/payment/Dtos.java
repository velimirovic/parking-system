package com.sep.qrplugin.payment;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Poruke plugin-a: od/ka PSP Core-u (camelCase, interni ugovor) i od/ka banci (snake_case, tabela 2). */
public final class Dtos {

    private Dtos() {
    }

    // ---------- PSP Core -> plugin ----------

    public record InitiateRequest(
            UUID pspTransactionId,
            String merchantId,
            BigDecimal amount,
            String currency,
            Map<String, String> merchantConfig,
            String returnUrl,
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
    public record RefundRequest(
            UUID refundId,
            UUID pspTransactionId,
            BigDecimal amount,
            String currency,
            String reason) {
    }

    /** status: COMPLETED (novac je vracen) ili REJECTED (povracaj nije moguc). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RefundResponse(String status, String reference, String message) {

        static RefundResponse completed(String reference) {
            return new RefundResponse("COMPLETED", reference, null);
        }

        static RefundResponse rejected(String message) {
            return new RefundResponse("REJECTED", null, message);
        }
    }

    // ---------- plugin -> PSP Core ----------

    /** Konacan rezultat placanja. status: SUCCESS, FAILED, EXPIRED ili ERROR. */
    public record PaymentResult(
            UUID pspTransactionId,
            String status,
            BigDecimal amount,
            String currency,
            String stan,
            Instant pspTimestamp,
            String globalTransactionId,
            Instant acquirerTimestamp,
            String responseCode) {
    }

    // ---------- plugin <-> banka ----------

    /** Tabela 2 + method = QR: banka umesto forme za karticu prikazuje IPS QR kod. */
    public record BankCreateRequest(
            @JsonProperty("merchant_id") String merchantId,
            @JsonProperty("amount") BigDecimal amount,
            @JsonProperty("currency") String currency,
            @JsonProperty("stan") String stan,
            @JsonProperty("psp_timestamp") Instant pspTimestamp,
            @JsonProperty("result_url") String resultUrl,
            @JsonProperty("notify_url") String notifyUrl,
            @JsonProperty("method") String method) {
    }

    public record BankCreateResponse(
            @JsonProperty("payment_id") String paymentId,
            @JsonProperty("payment_url") String paymentUrl,
            @JsonProperty("expires_at") Instant expiresAt,
            @JsonProperty("method") String method,
            @JsonProperty("qr_amount_rsd") BigDecimal qrAmountRsd,
            @JsonProperty("exchange_rate") BigDecimal exchangeRate) {
    }

    /** Povracaj: banka pronalazi placanje po MERCHANT_ID + STAN + PSP_TIMESTAMP. */
    public record BankRefundRequest(
            @JsonProperty("merchant_id") String merchantId,
            @JsonProperty("stan") String stan,
            @JsonProperty("psp_timestamp") Instant pspTimestamp,
            @JsonProperty("amount") BigDecimal amount,
            @JsonProperty("currency") String currency) {
    }

    public record BankRefundResponse(
            @JsonProperty("payment_id") String paymentId,
            @JsonProperty("status") String status,
            @JsonProperty("global_transaction_id") String globalTransactionId,
            @JsonProperty("refunded_at") Instant refundedAt) {
    }

    /** Status od banke (obavestenje ili odgovor na proveru). status: CREATED, APPROVED, DECLINED, EXPIRED. */
    public record BankStatus(
            @JsonProperty("payment_id") String paymentId,
            @JsonProperty("merchant_id") String merchantId,
            @JsonProperty("stan") String stan,
            @JsonProperty("psp_timestamp") Instant pspTimestamp,
            @JsonProperty("status") String status,
            @JsonProperty("response_code") String responseCode,
            @JsonProperty("amount") String amount,
            @JsonProperty("currency") String currency,
            @JsonProperty("global_transaction_id") String globalTransactionId,
            @JsonProperty("acquirer_timestamp") Instant acquirerTimestamp) {
    }
}
