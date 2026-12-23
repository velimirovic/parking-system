package com.sep.parking.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sep.parking.payment.PspClient;
import com.sep.parking.payment.PspException;
import com.sep.parking.payment.PspRefund;
import com.sep.parking.session.ParkingSession;
import com.sep.parking.session.PaymentOutcomeService;
import com.sep.parking.session.SessionAudit;
import com.sep.parking.session.SessionStatus;
import com.sep.parking.session.StatusActor;
import com.sep.parking.transaction.PaymentTransaction;
import com.sep.parking.transaction.PaymentTransactionRepository;
import com.sep.parking.transaction.RefundStatus;
import com.sep.parking.transaction.TransactionStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class RefundServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-22T11:00:00Z");
    private static final String ORDER = "PRK-20261222-ABC123";

    private final PaymentTransactionRepository transactions = mock(PaymentTransactionRepository.class);
    private final PaymentOutcomeService outcomes = mock(PaymentOutcomeService.class);
    private final PspClient psp = mock(PspClient.class);
    private final RefundService service = new RefundService(transactions, outcomes, psp, mock(SessionAudit.class),
            new TransactionTemplate(mock(PlatformTransactionManager.class)), Clock.fixed(NOW, ZoneOffset.UTC));
    private final PaymentTransaction tx = new PaymentTransaction();

    @BeforeEach
    void setUp() {
        ParkingSession session = new ParkingSession();
        session.setStatus(SessionStatus.EXPIRED);
        tx.setId(UUID.randomUUID());
        tx.setSession(session);
        tx.setMerchantOrderId(ORDER);
        tx.setRefundStatus(RefundStatus.REQUIRED);
        tx.setRefundReason("razlog");
        when(transactions.findByMerchantOrderId(ORDER)).thenReturn(Optional.of(tx));
        when(transactions.lockByMerchantOrderId(ORDER)).thenReturn(Optional.of(tx));
    }

    private static PspRefund refund(String status) {
        return new PspRefund("r-1", ORDER, status, new BigDecimal("60.00"), "RSD", null, null);
    }

    @Test
    void completedRefundIsAppliedThroughOutcomeService() {
        when(psp.refund(ORDER, "razlog")).thenReturn(refund("COMPLETED"));
        service.process(ORDER);
        verify(outcomes).apply(eq(ORDER), argThat(r -> r.status() == TransactionStatus.REFUNDED),
                eq(StatusActor.SYSTEM), any());
    }

    @Test
    void unavailablePspIsRetriedWithBackoff() {
        when(psp.refund(any(), any())).thenThrow(new PspException.Unavailable("x", null));
        service.process(ORDER);
        assertThat(tx.getRefundStatus()).isEqualTo(RefundStatus.REQUIRED);
        assertThat(tx.getRefundAttempts()).isEqualTo(1);
        assertThat(tx.getRefundNextAttemptAt()).isEqualTo(NOW.plusSeconds(15));
    }

    @Test
    void permanentRejectionNeedsManualHandling() {
        when(psp.refund(any(), any())).thenThrow(new PspException.Rejected(409, "NOT_REFUNDABLE", "x"));
        service.process(ORDER);
        assertThat(tx.getRefundStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(tx.getRefundNextAttemptAt()).isNull();
    }

    @Test
    void wrongCredentialsAreNotAPermanentRejection() {
        when(psp.refund(any(), any())).thenThrow(new PspException.Rejected(401, "UNAUTHORIZED", "x"));
        service.process(ORDER);
        assertThat(tx.getRefundStatus()).isEqualTo(RefundStatus.REQUIRED);
    }

    @Test
    void finishedRefundIsNotSentAgain() {
        tx.setRefundStatus(RefundStatus.REFUNDED);
        service.process(ORDER);
        verifyNoInteractions(psp);
    }

    @Test
    void backoffIsCapped() {
        assertThat(RefundService.backoff(3)).isEqualTo(Duration.ofSeconds(60));
        assertThat(RefundService.backoff(50)).isEqualTo(Duration.ofMinutes(30));
    }
}
