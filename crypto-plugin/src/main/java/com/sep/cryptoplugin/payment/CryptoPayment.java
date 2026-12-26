package com.sep.cryptoplugin.payment;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.Setter;

/** Kripto placanje jedne PSP transakcije: adresa napravljena samo za nju, iznos u satoshi-ma i zakljucan kurs. */
@Getter
@Setter
@Entity
@Table(name = "crypto_payment")
public class CryptoPayment {

    @Id
    private UUID transactionId;

    private String merchantId;
    private BigDecimal amount;
    private String currency;
    private BigDecimal exchangeRate;
    private long amountSats;
    private int keyIndex;
    private String address;
    private Instant rateLockedUntil;
    private String status;
    private String globalTransactionId;
    private Instant acquirerTimestamp;
    private String responseCode;
    private Instant nextCheckAt;
    private Instant coreNotifiedAt;
    private int coreAttempts;
    private Instant nextCoreAttemptAt;
    private Instant createdAt;
    private Instant updatedAt;

    @Version
    private Long version;

    public boolean isFinal() {
        return !"PENDING".equals(status);
    }

    @PrePersist
    void onCreate() {
        createdAt = Instant.now();
        updatedAt = createdAt;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
