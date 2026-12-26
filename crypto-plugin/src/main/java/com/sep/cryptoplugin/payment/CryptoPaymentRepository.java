package com.sep.cryptoplugin.payment;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

public interface CryptoPaymentRepository extends JpaRepository<CryptoPayment, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from CryptoPayment p where p.transactionId = :transactionId")
    Optional<CryptoPayment> findForUpdate(@Param("transactionId") UUID transactionId);
}
