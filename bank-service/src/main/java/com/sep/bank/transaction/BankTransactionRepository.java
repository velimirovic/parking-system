package com.sep.bank.transaction;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BankTransactionRepository extends JpaRepository<BankTransaction, UUID> {

    @Query("select t from BankTransaction t where t.paymentRequestId = :requestId and t.type <> 'REFUND'")
    Optional<BankTransaction> findPayment(@Param("requestId") UUID requestId);

    @Query("select t from BankTransaction t where t.paymentRequestId = :requestId and t.type = 'REFUND'")
    Optional<BankTransaction> findRefund(@Param("requestId") UUID requestId);

    /** Poslednja plaćanja sa računa kupca (pregled u mobilnoj aplikaciji). */
    List<BankTransaction> findTop20ByPayerAccountIdInOrderByCreatedAtDesc(Collection<UUID> payerAccountIds);
}
