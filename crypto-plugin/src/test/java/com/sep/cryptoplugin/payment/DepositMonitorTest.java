package com.sep.cryptoplugin.payment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** Pravila za uplate: iznos, rok, potvrde i druga uplata za isti nalog. */
class DepositMonitorTest {

    private static final Instant T0 = Instant.parse("2026-12-26T10:00:00Z");
    private static final Instant DEADLINE = T0.plusSeconds(900);

    private final CryptoPayment payment = payment();

    @Test
    void tacanIznosUspevaTekPoslePotvrde() {
        CryptoDeposit d = deposit(1434, 60, 0);
        evaluate(T0.plusSeconds(61), d);
        assertEquals("PENDING", payment.getStatus());

        d.setConfirmations(1);
        evaluate(T0.plusSeconds(600), d);
        assertEquals("APPROVED", payment.getStatus());
        assertEquals("ACCEPTED", d.getStatus());
        assertEquals(d.getTxid(), payment.getGlobalTransactionId());
        assertEquals(T0.plusSeconds(60), payment.getAcquirerTimestamp());
        assertNotNull(payment.getNextCoreAttemptAt());
    }

    @Test
    void uplataURokuPotvrdjenaPosleRokaUspeva() {
        CryptoDeposit d = deposit(1434, 890, 0);
        evaluate(DEADLINE.plusSeconds(300), d);
        assertEquals("PENDING", payment.getStatus());

        d.setConfirmations(1);
        evaluate(DEADLINE.plusSeconds(1200), d);
        assertEquals("APPROVED", payment.getStatus());
    }

    @Test
    void uplataPosleRokaSeVracaAPlacanjeIstice() {
        CryptoDeposit d = deposit(1434, 901, 1);
        evaluate(DEADLINE.plusSeconds(600), d);
        assertEquals("EXPIRED", payment.getStatus());
        assertEquals("RETURN_DUE", d.getStatus());
    }

    @Test
    void pogresanIznosSeVracaIPlacanjeSeOdbija() {
        CryptoDeposit less = deposit(1433, 60, 1);
        evaluate(T0.plusSeconds(600), less);
        assertEquals("DECLINED", payment.getStatus());
        assertEquals("RETURN_DUE", less.getStatus());
        assertNull(payment.getGlobalTransactionId());
    }

    @Test
    void pogresanIznosNeOdbijaPlacanjeAkoJeIspravanVecPoslat() {
        CryptoDeposit wrong = deposit(1000, 60, 1);
        CryptoDeposit right = deposit(1434, 120, 0);
        evaluate(T0.plusSeconds(600), wrong, right);
        assertEquals("PENDING", payment.getStatus());
        assertEquals("RETURN_DUE", wrong.getStatus());

        right.setConfirmations(1);
        evaluate(T0.plusSeconds(1200), wrong, right);
        assertEquals("APPROVED", payment.getStatus());
    }

    @Test
    void drugaUplataZaIstiNalogSeVraca() {
        CryptoDeposit first = deposit(1434, 60, 1);
        CryptoDeposit second = deposit(1434, 90, 1);
        evaluate(T0.plusSeconds(600), second, first);
        assertEquals("ACCEPTED", first.getStatus());
        assertEquals("RETURN_DUE", second.getStatus());
        assertEquals(first.getTxid(), payment.getGlobalTransactionId());
    }

    @Test
    void bezUplatePlacanjeIsticePosleRokaIPratiSeJosJedanDan() {
        evaluate(DEADLINE.minusSeconds(1));
        assertEquals("PENDING", payment.getStatus());
        evaluate(DEADLINE.plusSeconds(1));
        assertEquals("EXPIRED", payment.getStatus());
        assertNotNull(payment.getNextCheckAt());
        evaluate(T0.plusSeconds(25 * 3600));
        assertNull(payment.getNextCheckAt());
    }

    private void evaluate(Instant now, CryptoDeposit... deposits) {
        DepositMonitor.evaluate(payment, List.of(deposits), 1, now);
    }

    private static CryptoPayment payment() {
        CryptoPayment p = new CryptoPayment();
        p.setTransactionId(UUID.randomUUID());
        p.setAmountSats(1434);
        p.setRateLockedUntil(DEADLINE);
        p.setCreatedAt(T0);
        p.setStatus("PENDING");
        return p;
    }

    private static CryptoDeposit deposit(long sats, long seenAfterSeconds, int confirmations) {
        CryptoDeposit d = new CryptoDeposit();
        d.setTxid(UUID.randomUUID().toString());
        d.setAmountSats(sats);
        d.setFirstSeenAt(T0.plusSeconds(seenAfterSeconds));
        d.setConfirmations(confirmations);
        d.setStatus("SEEN");
        return d;
    }
}
