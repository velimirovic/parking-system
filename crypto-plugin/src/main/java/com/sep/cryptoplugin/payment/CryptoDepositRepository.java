package com.sep.cryptoplugin.payment;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface CryptoDepositRepository extends JpaRepository<CryptoDeposit, UUID> {

    List<CryptoDeposit> findByTransactionIdOrderByFirstSeenAtAscVoutAsc(UUID transactionId);
}
