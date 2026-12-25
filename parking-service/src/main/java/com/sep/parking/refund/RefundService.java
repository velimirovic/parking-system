package com.sep.parking.refund;

import com.sep.parking.payment.PspClient;
import com.sep.parking.payment.PspException;
import com.sep.parking.payment.PspRefund;
import com.sep.parking.session.ParkingSession;
import com.sep.parking.session.PaymentOutcomeService;
import com.sep.parking.session.PaymentResult;
import com.sep.parking.session.SessionAudit;
import com.sep.parking.session.StatusActor;
import com.sep.parking.transaction.PaymentTransaction;
import com.sep.parking.transaction.PaymentTransactionRepository;
import com.sep.parking.transaction.RefundStatus;
import com.sep.parking.transaction.TransactionStatus;
import java.time.Clock;
import java.time.Duration;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Izvrsava povracaj uplata za koje usluga nije realizovana (sesija nije aktivirana ili produzena). Parking
 * sistem samo trazi povracaj od PSP-a; PSP ga izvrsava istim nacinom placanja kojim je naplaceno.
 *
 * <p>Zahtev je idempotentan po MERCHANT_ORDER_ID: moze se ponavljati dok PSP, plugin ili banka ne rade, a
 * novac se vraca tacno jednom. Poziv PSP-u je van DB transakcije.
 */
@Service
public class RefundService {

    private static final Logger log = LoggerFactory.getLogger(RefundService.class);
    private static final Duration FIRST_RETRY = Duration.ofSeconds(15);
    private static final Duration MAX_RETRY = Duration.ofMinutes(30);

    private final PaymentTransactionRepository transactions;
    private final PaymentOutcomeService outcomes;
    private final PspClient psp;
    private final SessionAudit audit;
    private final TransactionTemplate tx;
    private final Clock clock;

    public RefundService(PaymentTransactionRepository transactions, PaymentOutcomeService outcomes, PspClient psp,
                         SessionAudit audit, TransactionTemplate tx, Clock clock) {
        this.transactions = transactions;
        this.outcomes = outcomes;
        this.psp = psp;
        this.audit = audit;
        this.tx = tx;
        this.clock = clock;
    }

    public void process(String merchantOrderId) {
        PaymentTransaction t = transactions.findByMerchantOrderId(merchantOrderId).orElse(null);
        if (t == null || t.getRefundStatus() != RefundStatus.REQUIRED) return;

        PspRefund refund;
        try {
            refund = psp.refund(merchantOrderId, t.getRefundReason());
        } catch (PspException.Unavailable e) {
            postpone(merchantOrderId, "PSP nije dostupan");
            return;
        } catch (PspException.Rejected e) {
            if (isPermanent(e.status())) {
                fail(merchantOrderId, "PSP: " + e.code());
            } else {
                postpone(merchantOrderId, "PSP: " + e.status() + " " + e.code());
            }
            return;
        }
        switch (refund.status() == null ? "" : refund.status()) {
            case "COMPLETED" -> outcomes.apply(merchantOrderId, new PaymentResult(TransactionStatus.REFUNDED,
                    refund.amount(), refund.currency(), null, null, null, null), StatusActor.SYSTEM,
                    "provera refundacije");
            case "REJECTED" -> fail(merchantOrderId,
                    refund.failureReason() == null ? "Povraćaj je odbijen" : refund.failureReason());
            // PSP je preuzeo zahtev; ishod javlja webhook-om, a ovo je rezervna provera
            default -> postpone(merchantOrderId, null);
        }
    }

    /** Ponavljanje nema smisla: nalog ne postoji, nije naplacen ili metoda ne podrzava povracaj. */
    private static boolean isPermanent(int status) {
        return status == 400 || status == 404 || status == 409 || status == 422;
    }

    private void postpone(String merchantOrderId, String error) {
        update(merchantOrderId, (t, session) -> {
            int attempts = t.getRefundAttempts() + 1;
            t.setRefundAttempts(attempts);
            t.setRefundNextAttemptAt(clock.instant().plus(backoff(attempts)));
            t.setRefundError(error);
        });
    }

    private void fail(String merchantOrderId, String reason) {
        String text = reason.length() > 200 ? reason.substring(0, 200) : reason;
        update(merchantOrderId, (t, session) -> {
            t.setRefundStatus(RefundStatus.FAILED);
            t.setRefundAttempts(t.getRefundAttempts() + 1);
            t.setRefundNextAttemptAt(null);
            t.setRefundError(text);
            audit.record(session, session.getStatus(), t.getId(), "REFUND_FAILED",
                    "Povraćaj nije izvršen, potrebna je ručna obrada", StatusActor.SYSTEM);
        });
        log.error("Povracaj za nalog {} nije moguc: {} - potrebna je rucna obrada", merchantOrderId, reason);
    }

    /** Menja red samo ako je povracaj i dalje otvoren (webhook ga je mozda vec zavrsio). */
    private void update(String merchantOrderId, BiConsumer<PaymentTransaction, ParkingSession> change) {
        tx.executeWithoutResult(s -> transactions.lockByMerchantOrderId(merchantOrderId)
                .filter(t -> t.getRefundStatus() == RefundStatus.REQUIRED)
                .ifPresent(t -> change.accept(t, t.getSession())));
    }

    static Duration backoff(int attempts) {
        Duration d = FIRST_RETRY.multipliedBy(1L << Math.min(attempts - 1, 10));
        return d.compareTo(MAX_RETRY) > 0 ? MAX_RETRY : d;
    }
}
