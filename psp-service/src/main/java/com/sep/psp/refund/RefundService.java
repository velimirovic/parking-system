package com.sep.psp.refund;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.sep.psp.audit.AuditAction;
import com.sep.psp.audit.AuditOutcome;
import com.sep.psp.audit.AuditService;
import com.sep.psp.common.exception.ApiException;
import com.sep.psp.merchant.Merchant;
import com.sep.psp.plugin.PluginDtos.RefundResponse;
import com.sep.psp.transaction.PspTransaction;
import com.sep.psp.transaction.PspTransactionRepository;
import com.sep.psp.transaction.TransactionStatus;
import com.sep.psp.transaction.TransactionStatusService;

import lombok.RequiredArgsConstructor;

/**
 * Zahtev klijenta za povracaj i primena odgovora plugin-a. Vraca se ceo naplaceni iznos, istim nacinom
 * placanja. Klijent ne salje iznos - PSP koristi iznos svoje transakcije, pa se ne moze vratiti vise
 * nego sto je naplaceno.
 */
@Service
@RequiredArgsConstructor
public class RefundService {

    private static final long MAX_BACKOFF_SECONDS = 3600;

    private final RefundRepository repository;
    private final PspTransactionRepository transactionRepository;
    private final TransactionStatusService statusService;
    private final AuditService auditService;

    public record RefundResult(PspTransaction transaction, Refund refund, boolean created) {
    }

    /** Idempotentno po MERCHANT_ORDER_ID: ponovljen zahtev vraca vec zapocetu refundaciju. */
    @Transactional
    public RefundResult request(Merchant merchant, String merchantOrderId, String reason) {
        UUID id = transactionRepository.findByMerchantIdAndMerchantOrderId(merchant.getId(), merchantOrderId)
                .map(PspTransaction::getId)
                .orElseThrow(() -> ApiException.notFound("Transakcija ne postoji"));
        // lock transakcije: dva paralelna zahteva ne mogu otvoriti dve refundacije
        PspTransaction t = transactionRepository.findByIdForUpdate(id).orElseThrow();
        Optional<Refund> existing = repository.findByTransactionId(id);
        if (existing.isPresent()) {
            return new RefundResult(t, existing.get(), false);
        }
        if (t.getStatus() != TransactionStatus.SUCCESS) {
            throw ApiException.conflict("NOT_REFUNDABLE", "Refundirati se može samo uspešno plaćena transakcija");
        }
        if (t.getPaymentMethod() == null || !t.getPaymentMethod().isSupportsRefund()) {
            throw ApiException.conflict("REFUND_NOT_SUPPORTED", "Izabrani način plaćanja ne podržava povraćaj");
        }
        Refund refund = new Refund();
        refund.setTransactionId(id);
        refund.setAmount(t.getAmount());
        refund.setCurrency(t.getCurrency());
        refund.setReason(reason);
        refund.setStatus(RefundStatus.PENDING);
        refund.setNextAttemptAt(Instant.now());
        repository.save(refund);
        auditService.recordInTransaction("MERCHANT_API", merchant.getMerchantCode(), AuditAction.REFUND_REQUEST,
                "TRANSACTION", id.toString(), AuditOutcome.SUCCESS, reason);
        return new RefundResult(t, refund, true);
    }

    /** Odgovor plugin-a; null znaci da plugin nije dostupan i da se pokusaj ponavlja. */
    @Transactional
    public void applyResult(UUID refundId, RefundResponse response) {
        Refund refund = repository.findById(refundId).orElseThrow();
        PspTransaction t = transactionRepository.findByIdForUpdate(refund.getTransactionId()).orElseThrow();
        if (refund.getStatus() != RefundStatus.PENDING) {
            return;
        }
        refund.setAttemptCount(refund.getAttemptCount() + 1);
        if (response != null && response.completed()) {
            refund.setStatus(RefundStatus.COMPLETED);
            refund.setExternalReference(response.reference());
            refund.setCompletedAt(Instant.now());
            refund.setNextAttemptAt(null);
            statusService.refund(t, response.reference());
        } else if (response != null && response.rejected()) {
            refund.setStatus(RefundStatus.REJECTED);
            refund.setFailureReason(truncate(response.message() == null ? "Povraćaj je odbijen" : response.message()));
            refund.setNextAttemptAt(null);
            auditService.recordInTransaction(AuditService.ACTOR_SYSTEM, "psp-core", AuditAction.REFUND_REJECTED,
                    "TRANSACTION", t.getId().toString(), AuditOutcome.FAILURE, refund.getFailureReason());
        } else {
            long backoff = Math.min(MAX_BACKOFF_SECONDS, 5L << Math.min(refund.getAttemptCount(), 10));
            refund.setNextAttemptAt(Instant.now().plusSeconds(backoff));
        }
    }

    private static String truncate(String value) {
        return value.length() > 200 ? value.substring(0, 200) : value;
    }
}
