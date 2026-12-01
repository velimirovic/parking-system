package com.sep.qrplugin.payment;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

public interface QrPaymentRepository extends JpaRepository<QrPayment, UUID> {

    Optional<QrPayment> findByTransactionId(UUID transactionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select q from QrPayment q where q.transactionId = :transactionId")
    Optional<QrPayment> findByTransactionIdForUpdate(@Param("transactionId") UUID transactionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select q from QrPayment q where q.bankPaymentId = :paymentId")
    Optional<QrPayment> findByBankPaymentIdForUpdate(@Param("paymentId") String paymentId);

    @Query(value = "select nextval('qr_plugin.stan_seq')", nativeQuery = true)
    long nextStan();

    /** Konacni rezultati koje PSP Core jos nije potvrdio. */
    @Query("""
            select q.transactionId from QrPayment q
            where q.coreNotifiedAt is null and q.status in ('APPROVED', 'DECLINED', 'EXPIRED', 'ERROR')
              and q.nextCoreAttemptAt <= :now
            order by q.nextCoreAttemptAt
            """)
    List<UUID> findUnforwarded(@Param("now") Instant now, Pageable page);

    /** Otvorena QR placanja ciji je status vreme da se proveri kod banke. */
    @Query("""
            select q.transactionId from QrPayment q
            where q.status = 'PENDING' and q.nextStatusCheckAt <= :now
            order by q.nextStatusCheckAt
            """)
    List<UUID> findDueForStatusCheck(@Param("now") Instant now, Pageable page);
}
