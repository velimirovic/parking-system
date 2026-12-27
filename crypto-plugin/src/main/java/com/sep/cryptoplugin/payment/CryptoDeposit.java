package com.sep.cryptoplugin.payment;

import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.DynamicUpdate;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * Jedna uplata (izlaz transakcije na mrezi) na adresu placanja.
 * DynamicUpdate: pracenje potvrda ne sme da pregazi povracaj koji {@link DepositReturner} upisuje u isto vreme.
 */
@Getter
@Setter
@Entity
@DynamicUpdate
@Table(name = "crypto_deposit")
public class CryptoDeposit {

    @Id
    @GeneratedValue
    private UUID id;

    private UUID transactionId;
    private String txid;
    private int vout;
    private long amountSats;
    private String senderAddress;
    private Instant firstSeenAt;
    private int confirmations;
    private String status;
    private String returnTxid;
    private String returnRawTx;
    private Instant nextReturnAt = Instant.now();
    private Instant returnedAt;

    boolean seen() {
        return "SEEN".equals(status);
    }
}
