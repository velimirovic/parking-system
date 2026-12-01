package com.sep.bank.mobile;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Sesija mobilne aplikacije. U bazi je samo SHA-256 tokena - procureli red ne daje pristup nalogu. */
@Getter
@Setter
@Entity
@Table(name = "mobile_session")
public class MobileSession {

    @Id
    private UUID id;

    private String tokenHash;
    private UUID customerId;
    private Instant createdAt;
    private Instant lastUsedAt;
    private Instant expiresAt;
    private Instant revokedAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
    }
}
