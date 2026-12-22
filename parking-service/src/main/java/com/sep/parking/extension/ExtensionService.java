package com.sep.parking.extension;

import com.sep.parking.common.exception.ApiException;
import com.sep.parking.extension.ExtensionDtos.ExtensionQuote;
import com.sep.parking.extension.ExtensionDtos.ExtensionRequest;
import com.sep.parking.session.ParkingSession;
import com.sep.parking.session.ParkingSessionRepository;
import com.sep.parking.session.PaymentInitiationService;
import com.sep.parking.session.PaymentStatusSync;
import com.sep.parking.session.SessionDtos.CreateSessionResponse;
import com.sep.parking.session.SessionMapper;
import com.sep.parking.session.StatusActor;
import com.sep.parking.transaction.PaymentTransaction;
import com.sep.parking.transaction.PaymentTransactionRepository;
import com.sep.parking.zone.ParkingZone;
import com.sep.parking.zone.ParkingZoneRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Produzenje aktivne parking sesije: obracun, kreiranje naloga i inicijalizacija nove transakcije na PSP-u.
 * Produzenje se primenjuje tek posle potvrde placanja ({@link ExtensionApplier}).
 */
@Service
public class ExtensionService {

    /** Otvoreno produzenje bez roka placanja na PSP-u (PSP nije bio dostupan) smatra se zastarelim posle ovoga. */
    private static final Duration STALE_WITHOUT_EXPIRY = Duration.ofMinutes(15);

    private final ParkingSessionRepository sessions;
    private final ParkingZoneRepository zones;
    private final PaymentTransactionRepository transactions;
    private final ExtensionRules rules;
    private final ExtensionCreationService creation;
    private final PaymentInitiationService initiation;
    private final PaymentStatusSync statusSync;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ExtensionService(ParkingSessionRepository sessions, ParkingZoneRepository zones,
                            PaymentTransactionRepository transactions, ExtensionRules rules,
                            ExtensionCreationService creation, PaymentInitiationService initiation,
                            PaymentStatusSync statusSync, TransactionTemplate tx, Clock clock) {
        this.sessions = sessions;
        this.zones = zones;
        this.transactions = transactions;
        this.rules = rules;
        this.creation = creation;
        this.initiation = initiation;
        this.statusSync = statusSync;
        this.tx = tx;
        this.clock = clock;
    }

    /** Obracun produzenja i provera pravila (nista ne kreira). */
    public ExtensionQuote quote(UUID userId, UUID sessionId, int durationMinutes) {
        return tx.execute(s -> {
            ParkingSession session = load(userId, sessionId);
            ParkingZone zone = zones.findWithTariffs(session.getZone().getId())
                    .orElseThrow(() -> ApiException.notFound("ZONE_NOT_FOUND", "Zona nije pronađena."));
            List<PaymentTransaction> open = transactions.findOpenExtensions(sessionId);
            return rules.evaluate(session, zone, durationMinutes, clock.instant(),
                    open.isEmpty() ? null : SessionMapper.payment(open.get(0)));
        });
    }

    /**
     * Kreira nalog za produzenje i inicijalizuje transakciju na PSP-u; vraca redirect_url na checkout.
     * Vreme isteka sesije se ne menja dok PSP ne potvrdi uspesno placanje.
     */
    public CreateSessionResponse create(UUID userId, UUID sessionId, ExtensionRequest request) {
        settleStaleExtensions(userId, sessionId);
        UUID transactionId;
        try {
            transactionId = creation.createOrReuse(userId, sessionId, request);
        } catch (DataIntegrityViolationException e) {
            // paralelan zahtev je upravo upisao otvoreno produzenje (ux_payment_open_extension) ili isti requestId
            transactionId = tx.execute(s -> creation.reuse(userId, sessionId, request.requestId()).orElse(null));
            if (transactionId == null) {
                throw ExtensionCreationService.inProgress();
            }
        }
        return initiation.initiate(transactionId);
    }

    /**
     * Otvoreno produzenje kome je istekao rok placanja proverava se na PSP-u pre novog pokusaja, da korisnik ne
     * bi cekao periodicnu proveru. Ako je ono ipak placeno, primenjuje se, a novi zahtev se racuna od novog kraja.
     */
    private void settleStaleExtensions(UUID userId, UUID sessionId) {
        Instant now = clock.instant();
        List<String> stale = tx.execute(s -> {
            load(userId, sessionId);
            return transactions.findOpenExtensions(sessionId).stream()
                    .filter(t -> t.getPaymentExpiresAt() != null ? t.getPaymentExpiresAt().isBefore(now)
                            : t.getCreatedAt().plus(STALE_WITHOUT_EXPIRY).isBefore(now))
                    .map(PaymentTransaction::getMerchantOrderId)
                    .toList();
        });
        for (String orderId : stale) {
            statusSync.sync(orderId, StatusActor.SYSTEM, "provera pre novog produženja");
        }
    }

    private ParkingSession load(UUID userId, UUID sessionId) {
        return sessions.findForUser(sessionId, userId)
                .orElseThrow(() -> ApiException.notFound("SESSION_NOT_FOUND", "Sesija nije pronađena."));
    }
}
