package com.sep.bank.paymentrequest;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.sep.bank.account.AccountRepository;
import com.sep.bank.common.exception.ApiException;
import com.sep.bank.paymentrequest.PspApiDtos.RefundPaymentRequest;
import com.sep.bank.paymentrequest.PspApiDtos.RefundPaymentResponse;
import com.sep.bank.transaction.BankTransaction;
import com.sep.bank.transaction.BankTransactionRepository;
import com.sep.bank.transaction.GlobalTransactionIds;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Povracaj placanja karticom ili IPS QR kodom: oslobadja iznos koji je rezervisan na racunu kupca, u valuti
 * i po kursu iz trenutka placanja (kupac dobija tacno onoliko koliko mu je rezervisano).
 *
 * <p>Zahtev za placanje se zakljucava, a povracaj je poseban red u bank_transaction sa jedinstvenim indeksom,
 * pa se isto placanje ne moze vratiti dvaput ni kada PSP ponovi zahtev.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RefundService {

    private final PaymentRequestRepository requestRepository;
    private final BankTransactionRepository transactionRepository;
    private final AccountRepository accountRepository;

    @Transactional
    public RefundPaymentResponse refund(RefundPaymentRequest input) {
        String paymentId = requestRepository.findByMerchantCodeAndStanAndPspTimestamp(input.merchantId(), input.stan(),
                        input.pspTimestamp().truncatedTo(ChronoUnit.MICROS))
                .map(PaymentRequest::getPaymentId)
                .orElseThrow(() -> ApiException.notFound("Zahtev za placanje ne postoji"));
        PaymentRequest request = requestRepository.findByPaymentIdForUpdate(paymentId).orElseThrow();

        Optional<BankTransaction> existing = transactionRepository.findRefund(request.getId());
        if (existing.isPresent()) {
            return response(paymentId, existing.get());
        }
        BankTransaction payment = transactionRepository.findPayment(request.getId())
                .filter(t -> "RESERVED".equals(t.getStatus()))
                .orElseThrow(() -> ApiException.conflict("NOT_REFUNDABLE", "Placanje nije odobreno"));
        if (payment.getAmount().compareTo(input.amount()) != 0 || !payment.getCurrency().equals(input.currency())) {
            throw ApiException.conflict("AMOUNT_MISMATCH", "Iznos povracaja se ne poklapa sa placanjem");
        }
        if (accountRepository.release(payment.getPayerAccountId(), payment.getDebitAmount()) == 0) {
            throw new IllegalStateException("Rezervacija za placanje " + paymentId + " ne postoji");
        }

        BankTransaction refund = new BankTransaction();
        refund.setPaymentRequestId(payment.getPaymentRequestId());
        refund.setPayerAccountId(payment.getPayerAccountId());
        refund.setPayeeAccountId(payment.getPayeeAccountId());
        refund.setGlobalTransactionId(GlobalTransactionIds.next());
        refund.setAmount(payment.getAmount());
        refund.setCurrency(payment.getCurrency());
        refund.setDebitAmount(payment.getDebitAmount());
        refund.setDebitCurrency(payment.getDebitCurrency());
        refund.setExchangeRate(payment.getExchangeRate());
        refund.setType("REFUND");
        refund.setStatus("REFUNDED");
        refund.setResponseCode("00");
        refund.setCardLast4(payment.getCardLast4());
        refund.setAcquirerTimestamp(Instant.now());
        transactionRepository.save(refund);
        log.info("Povracaj {} za placanje {}: {} {}", refund.getGlobalTransactionId(), paymentId,
                refund.getDebitAmount(), refund.getDebitCurrency());
        return response(paymentId, refund);
    }

    private static RefundPaymentResponse response(String paymentId, BankTransaction refund) {
        return new RefundPaymentResponse(paymentId, refund.getStatus(), refund.getGlobalTransactionId(),
                refund.getAcquirerTimestamp());
    }
}
