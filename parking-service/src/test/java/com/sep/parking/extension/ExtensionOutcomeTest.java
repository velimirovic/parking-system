package com.sep.parking.extension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sep.parking.notification.NotificationScheduler;
import com.sep.parking.session.ParkingSession;
import com.sep.parking.session.ParkingSessionRepository;
import com.sep.parking.session.PaymentOutcome;
import com.sep.parking.session.PaymentOutcomeService;
import com.sep.parking.session.PaymentResult;
import com.sep.parking.session.SessionAudit;
import com.sep.parking.session.SessionStatus;
import com.sep.parking.session.StatusActor;
import com.sep.parking.transaction.PaymentTransaction;
import com.sep.parking.transaction.PaymentTransactionRepository;
import com.sep.parking.transaction.RefundStatus;
import com.sep.parking.transaction.TransactionPurpose;
import com.sep.parking.transaction.TransactionStatus;
import com.sep.parking.vehicle.Vehicle;
import com.sep.parking.zone.ParkingZone;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

/**
 * Primena ishoda placanja produzenja (specijalni slucaj 7): odlucuje trenutak odobrenja placanja, a ne trenutak
 * kada potvrda stigne; neuspeh nikad ne menja placeno vreme.
 */
class ExtensionOutcomeTest {

    private static final String ORDER = "PRK-20261114-EXT001";
    /** kraj placenog vremena pre produzenja */
    private static final Instant END = Instant.parse("2026-11-16T11:00:00Z");

    private final PaymentTransactionRepository transactions = mock(PaymentTransactionRepository.class);
    private final ParkingSessionRepository sessions = mock(ParkingSessionRepository.class);
    private final SessionAudit audit = mock(SessionAudit.class);
    private final NotificationScheduler notifications = mock(NotificationScheduler.class);

    private ParkingSession session;
    private PaymentTransaction tx;

    private PaymentOutcomeService serviceAt(Instant now) {
        return new PaymentOutcomeService(transactions, sessions, audit,
                new ExtensionApplier(sessions, audit, notifications), notifications, Clock.fixed(now, ZoneOffset.UTC));
    }

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        Vehicle vehicle = new Vehicle();
        vehicle.setId(UUID.randomUUID());
        ParkingZone zone = new ParkingZone();
        zone.setExtensionAllowed(true);
        zone.setMaxExtensions(2);
        zone.setMaxTotalMinutes(180);
        session = new ParkingSession();
        session.setId(UUID.randomUUID());
        session.setVehicle(vehicle);
        session.setZone(zone);
        session.setStatus(SessionStatus.ACTIVE);
        session.setDurationMinutes(60);
        session.setStartsAt(END.minusSeconds(3600));
        session.setEndsAt(END);
        session.setAmount(new BigDecimal("120.00"));
        session.setCurrency("RSD");

        tx = new PaymentTransaction();
        tx.setId(UUID.randomUUID());
        tx.setSession(session);
        tx.setMerchantOrderId(ORDER);
        tx.setPurpose(TransactionPurpose.EXTENSION);
        tx.setDurationMinutes(30);
        tx.setPeriodStartsAt(END);
        tx.setAmount(new BigDecimal("60.00"));
        tx.setCurrency("RSD");
        tx.setStatus(TransactionStatus.PENDING);
        tx.setCreatedAt(END.minusSeconds(300));
        when(transactions.lockByMerchantOrderId(ORDER)).thenReturn(Optional.of(tx));
        when(sessions.lockById(session.getId())).thenReturn(Optional.of(session));
        when(sessions.existsOtherActive(any(), any(), any(), eq(SessionStatus.ACTIVE))).thenReturn(false);
    }

    private static PaymentResult result(TransactionStatus status, Instant approvedAt) {
        return new PaymentResult(status, new BigDecimal("60.00"), "RSD", "QR", "psp-1", "GTX-1", approvedAt);
    }

    @org.junit.jupiter.api.Test
    void approvedBeforeExpiryExtendsWithoutGap() {
        Instant approved = END.minusSeconds(120);
        PaymentOutcome outcome = serviceAt(END.minusSeconds(60))
                .apply(ORDER, result(TransactionStatus.SUCCESS, approved), StatusActor.PSP, "webhook");

        assertThat(outcome).isEqualTo(PaymentOutcome.EXTENDED);
        assertThat(session.getStatus()).isEqualTo(SessionStatus.ACTIVE);
        assertThat(session.getEndsAt()).isEqualTo(END.plusSeconds(1800));
        assertThat(session.getDurationMinutes()).isEqualTo(90);
        assertThat(session.getAmount()).isEqualByComparingTo("180.00");
        assertThat(session.getExtensionCount()).isEqualTo(1);
        assertThat(tx.getRefundStatus()).isNull();
        verify(notifications).schedule(session);
        verify(audit).record(eq(session), eq(SessionStatus.ACTIVE), eq(tx.getId()), eq("SESSION_EXTENDED"), any(),
                eq(StatusActor.PSP));
    }

    @org.junit.jupiter.api.Test
    void lateConfirmationOfPaymentApprovedBeforeExpiryReactivatesSession() {
        // posao isteka je vec zatvorio sesiju, a potvrda placanja odobrenog pre isteka stize 5 min kasnije
        session.setStatus(SessionStatus.EXPIRED);
        session.setClosedAt(END);
        Instant approved = END.minusSeconds(30);

        PaymentOutcome outcome = serviceAt(END.plusSeconds(300))
                .apply(ORDER, result(TransactionStatus.SUCCESS, approved), StatusActor.SYSTEM, "provera statusa");

        assertThat(outcome).isEqualTo(PaymentOutcome.EXTENDED);
        assertThat(session.getStatus()).isEqualTo(SessionStatus.ACTIVE);
        assertThat(session.getClosedAt()).isNull();
        assertThat(session.getEndsAt()).isEqualTo(END.plusSeconds(1800));
        verify(audit).record(eq(session), eq(SessionStatus.EXPIRED), eq(tx.getId()),
                eq("SESSION_EXTENDED_AFTER_EXPIRY"), any(), eq(StatusActor.SYSTEM));
    }

    @org.junit.jupiter.api.Test
    void paymentApprovedAfterExpiryIsNotAppliedAndIsRefunded() {
        Instant approved = END.plusSeconds(45);
        PaymentOutcome outcome = serviceAt(END.plusSeconds(60))
                .apply(ORDER, result(TransactionStatus.SUCCESS, approved), StatusActor.PSP, "webhook");

        assertThat(outcome).isEqualTo(PaymentOutcome.REFUND_REQUIRED);
        assertThat(session.getStatus()).isEqualTo(SessionStatus.EXPIRED);
        assertThat(session.getEndsAt()).isEqualTo(END);
        assertThat(session.getExtensionCount()).isZero();
        assertThat(tx.getStatus()).isEqualTo(TransactionStatus.SUCCESS);
        assertThat(tx.getRefundStatus()).isEqualTo(RefundStatus.REQUIRED);
        verify(audit).record(eq(session), eq(SessionStatus.EXPIRED), eq(tx.getId()), eq("EXTENSION_REJECTED_LATE"),
                any(), eq(StatusActor.PSP));
        verify(notifications).cancel(session.getId());
        verify(notifications, never()).schedule(any());
    }

    @org.junit.jupiter.api.Test
    void veryLateConfirmationKeepsSessionExpiredWithoutNotification() {
        // potvrda stize kada je i produzeno vreme vec proslo
        session.setStatus(SessionStatus.EXPIRED);
        session.setClosedAt(END);
        PaymentOutcome outcome = serviceAt(END.plusSeconds(7200))
                .apply(ORDER, result(TransactionStatus.SUCCESS, END.minusSeconds(1)), StatusActor.SYSTEM, "provera statusa");

        assertThat(outcome).isEqualTo(PaymentOutcome.EXTENDED);
        assertThat(session.getStatus()).isEqualTo(SessionStatus.EXPIRED);
        assertThat(session.getClosedAt()).isEqualTo(END.plusSeconds(1800));
        verify(notifications, never()).schedule(any());
    }

    @org.junit.jupiter.api.Test
    void refundedExtensionDoesNotChangeSession() {
        PaymentOutcomeService service = serviceAt(END.plusSeconds(60));
        service.apply(ORDER, result(TransactionStatus.SUCCESS, END.plusSeconds(45)), StatusActor.PSP, "webhook");
        PaymentOutcome outcome = service.apply(ORDER, result(TransactionStatus.REFUNDED, null), StatusActor.PSP,
                "webhook");

        assertThat(outcome).isEqualTo(PaymentOutcome.REFUNDED);
        assertThat(tx.getRefundStatus()).isEqualTo(RefundStatus.REFUNDED);
        assertThat(session.getStatus()).isEqualTo(SessionStatus.EXPIRED);
        assertThat(session.getEndsAt()).isEqualTo(END);
    }

    @org.junit.jupiter.api.Test
    void failedExtensionKeepsPaidTime() {
        PaymentOutcome outcome = serviceAt(END.minusSeconds(60))
                .apply(ORDER, result(TransactionStatus.FAILED, null), StatusActor.PSP, "webhook");

        assertThat(outcome).isEqualTo(PaymentOutcome.EXTENSION_FAILED);
        assertThat(session.getStatus()).isEqualTo(SessionStatus.ACTIVE);
        assertThat(session.getEndsAt()).isEqualTo(END);
        assertThat(session.getAmount()).isEqualByComparingTo("120.00");
        assertThat(tx.getStatus()).isEqualTo(TransactionStatus.FAILED);
    }

    @org.junit.jupiter.api.Test
    void reactivationIsRefusedWhenVehicleAlreadyHasNewSession() {
        session.setStatus(SessionStatus.EXPIRED);
        when(sessions.existsOtherActive(any(), any(), any(), eq(SessionStatus.ACTIVE))).thenReturn(true);

        PaymentOutcome outcome = serviceAt(END.plusSeconds(600))
                .apply(ORDER, result(TransactionStatus.SUCCESS, END.minusSeconds(10)), StatusActor.PSP, "webhook");

        assertThat(outcome).isEqualTo(PaymentOutcome.REFUND_REQUIRED);
        assertThat(session.getStatus()).isEqualTo(SessionStatus.EXPIRED);
        assertThat(session.getEndsAt()).isEqualTo(END);
    }

    @org.junit.jupiter.api.Test
    void repeatedConfirmationDoesNotExtendTwice() {
        Instant approved = END.minusSeconds(120);
        PaymentOutcomeService service = serviceAt(END.minusSeconds(60));
        service.apply(ORDER, result(TransactionStatus.SUCCESS, approved), StatusActor.PSP, "webhook");
        PaymentOutcome second = service.apply(ORDER, result(TransactionStatus.SUCCESS, approved), StatusActor.SYSTEM,
                "provera statusa");

        assertThat(second).isEqualTo(PaymentOutcome.DUPLICATE);
        assertThat(session.getEndsAt()).isEqualTo(END.plusSeconds(1800));
        assertThat(session.getExtensionCount()).isEqualTo(1);
    }
}
