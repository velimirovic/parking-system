package com.sep.parking.payment;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.Instant;

/** Odgovor PSP-a za POST /transactions/{merchant_order_id}/refund; status: PENDING, COMPLETED ili REJECTED. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PspRefund(
        @JsonProperty("refund_id") String refundId,
        @JsonProperty("merchant_order_id") String merchantOrderId,
        @JsonProperty("status") String status,
        @JsonProperty("amount") BigDecimal amount,
        @JsonProperty("currency") String currency,
        @JsonProperty("failure_reason") String failureReason,
        @JsonProperty("completed_at") Instant completedAt) {
}
