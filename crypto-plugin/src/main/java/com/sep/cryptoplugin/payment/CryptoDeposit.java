package com.sep.cryptoplugin.payment;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Jedna uplata (izlaz transakcije na mrezi) na adresu placanja. */
@Getter
@Setter
@Entity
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

    boolean seen() {
        return "SEEN".equals(status);
    }
}
