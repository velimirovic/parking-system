package com.sep.bank.mobile;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/** API mobilne aplikacije banke kupca (IPS "skeniraj i plati"). */
public final class MobileDtos {

    private MobileDtos() {
    }

    public record LoginRequest(String username, String password) {

        @Override
        public String toString() {
            return "LoginRequest[username=" + username + ", password=***]";
        }
    }

    public record LoginResponse(String token, String fullName, String username, int idleMinutes) {
    }

    public record AccountView(String accountNumber, String currency, BigDecimal balance, BigDecimal reserved,
                              BigDecimal available) {
    }

    public record Profile(String fullName, String username, List<AccountView> accounts) {
    }

    /** Stavka istorije: rezervacija ili odbijeno plaćanje sa računa kupca. */
    public record TransactionView(String globalTransactionId, String type, String status, String responseCode,
                                  String payeeName, BigDecimal amount, String currency, BigDecimal debitAmount,
                                  String debitCurrency, String cardLast4, Instant createdAt) {
    }

    /** Sadržaj skeniranog QR koda (tekst) i račun sa kog se plaća. */
    public record IpsRequest(String payload, String accountNumber) {
    }

    /**
     * Pregled pre potvrde plaćanja: šta piše u QR kodu i na šta se odnosi u banci.
     *
     * @param originalAmount   iznos prodavca u valuti porudžbine (npr. 12,00 EUR)
     * @param exchangeRate     kurs po kom je iznos preračunat u dinare
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record IpsPreview(String recipientName, String recipientAccount, BigDecimal amountRsd, String paymentCode,
                             String purpose, String reference, BigDecimal originalAmount, String originalCurrency,
                             BigDecimal exchangeRate, Instant expiresAt, Instant serverTime) {
    }

    /** status: APPROVED ili DECLINED. */
    public record IpsResult(String status, String responseCode, String message, String globalTransactionId,
                            BigDecimal amountRsd, String recipientName, String payerAccount) {
    }
}
