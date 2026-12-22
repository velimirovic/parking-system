package com.sep.parking.extension;

import com.sep.parking.common.config.ParkingTime;
import com.sep.parking.common.exception.ApiException;
import com.sep.parking.extension.ExtensionDtos.ExtensionQuote;
import com.sep.parking.extension.ExtensionDtos.ExtensionRequest;
import com.sep.parking.session.ParkingSession;
import com.sep.parking.session.ParkingSessionRepository;
import com.sep.parking.session.SessionAudit;
import com.sep.parking.session.SessionDtos.RuleCheck;
import com.sep.parking.session.StatusActor;
import com.sep.parking.transaction.OrderIdGenerator;
import com.sep.parking.transaction.PaymentTransaction;
import com.sep.parking.transaction.PaymentTransactionRepository;
import com.sep.parking.transaction.TransactionPurpose;
import com.sep.parking.transaction.TransactionStatus;
import com.sep.parking.zone.ParkingZone;
import com.sep.parking.zone.ParkingZoneRepository;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Kreira nalog za produzenje (nova platna transakcija povezana sa postojecom sesijom) u jednoj DB transakciji.
 *
 * <p>Specijalni slucaj 6 - istovremeno produzenje: red sesije se zakljucava ({@code SELECT ... FOR UPDATE}), pa
 * dva paralelna zahteva za istu sesiju idu jedan za drugim. Drugi zahtev vidi otvoreno produzenje prvog i dobija
 * {@code 409 EXTENSION_IN_PROGRESS}; isti requestId (dvostruki klik) vraca isti nalog. Delimicni jedinstveni
 * indeks {@code ux_payment_open_extension} je ista garancija na nivou baze.
 */
@Service
public class ExtensionCreationService {

    private static final Logger log = LoggerFactory.getLogger(ExtensionCreationService.class);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    private final PaymentTransactionRepository transactions;
    private final ParkingSessionRepository sessions;
    private final ParkingZoneRepository zones;
    private final ExtensionRules rules;
    private final OrderIdGenerator orderIds;
    private final SessionAudit audit;
    private final Clock clock;

    public ExtensionCreationService(PaymentTransactionRepository transactions, ParkingSessionRepository sessions,
                                    ParkingZoneRepository zones, ExtensionRules rules, OrderIdGenerator orderIds,
                                    SessionAudit audit, Clock clock) {
        this.transactions = transactions;
        this.sessions = sessions;
        this.zones = zones;
        this.rules = rules;
        this.orderIds = orderIds;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional
    public UUID createOrReuse(UUID userId, UUID sessionId, ExtensionRequest request) {
        Optional<UUID> existing = reuse(userId, sessionId, request.requestId());
        if (existing.isPresent()) {
            return existing.get();
        }

        ParkingSession session = sessions.lockById(sessionId)
                .filter(s -> s.getUser().getId().equals(userId))
                .orElseThrow(() -> ApiException.notFound("SESSION_NOT_FOUND", "Sesija nije pronađena."));
        // paralelni zahtev sa istim requestId je mozda upravo upisao nalog dok smo cekali na lock
        existing = reuse(userId, sessionId, request.requestId());
        if (existing.isPresent()) {
            return existing.get();
        }
        if (!transactions.findOpenExtensions(sessionId).isEmpty()) {
            throw inProgress();
        }

        ParkingZone zone = zones.findWithTariffs(session.getZone().getId())
                .orElseThrow(() -> ApiException.notFound("ZONE_NOT_FOUND", "Zona nije pronađena."));
        Instant now = clock.instant();
        ExtensionQuote quote = rules.evaluate(session, zone, request.durationMinutes(), now, null);
        if (!quote.valid()) {
            RuleCheck failed = ExtensionRules.firstFailure(quote);
            throw ApiException.unprocessable("RULE_VIOLATION",
                    failed == null || failed.message() == null ? "Produženje nije dozvoljeno po pravilima zone."
                            : failed.message());
        }
        // cena koju je korisnik video mora biti iznos koji se salje na placanje (specijalni slucaj 1)
        if (quote.amount().compareTo(request.expectedAmount()) != 0) {
            throw ApiException.conflict("PRICE_CHANGED",
                    "Cena produženja je u međuvremenu promenjena na " + money(quote.amount()) + " "
                            + quote.currency() + ". Proverite obračun i potvrdite ponovo.");
        }

        PaymentTransaction tx = new PaymentTransaction();
        tx.setId(UUID.randomUUID());
        tx.setSession(session);
        tx.setUserId(userId);
        tx.setMerchantOrderId(orderIds.next());
        tx.setPurpose(TransactionPurpose.EXTENSION);
        tx.setDurationMinutes(request.durationMinutes());
        tx.setPeriodStartsAt(session.getEndsAt());
        tx.setAmount(quote.amount());
        tx.setCurrency(quote.currency());
        tx.setStatus(TransactionStatus.INIT);
        tx.setIdempotencyKey(request.requestId());
        tx.setCreatedAt(now);
        transactions.saveAndFlush(tx);

        audit.record(session, session.getStatus(), tx.getId(), "EXTENSION_REQUESTED",
                "Nalog " + tx.getMerchantOrderId() + " · +" + tx.getDurationMinutes() + " min (do "
                        + HHMM.format(quote.newEndsAt().atZone(ParkingTime.ZONE)) + ") · " + money(tx.getAmount())
                        + " " + tx.getCurrency() + " · plaćanje mora biti odobreno do "
                        + HHMM.format(session.getEndsAt().atZone(ParkingTime.ZONE)),
                StatusActor.USER);
        log.info("Kreiran nalog za produzenje {} (sesija {}, +{} min, {} {})", tx.getMerchantOrderId(),
                session.getId(), tx.getDurationMinutes(), tx.getAmount(), tx.getCurrency());
        return tx.getId();
    }

    /** Isti requestId vraca vec kreiran nalog, ali samo ako je to produzenje iste sesije. */
    Optional<UUID> reuse(UUID userId, UUID sessionId, String requestId) {
        return transactions.findByUserIdAndIdempotencyKey(userId, requestId).map(t -> {
            if (t.getPurpose() != TransactionPurpose.EXTENSION || !t.getSession().getId().equals(sessionId)) {
                throw ApiException.conflict("REQUEST_ID_REUSED", "ID zahteva je već iskorišćen za drugi nalog.");
            }
            return t.getId();
        });
    }

    static ApiException inProgress() {
        return ApiException.conflict("EXTENSION_IN_PROGRESS",
                "Produženje ove sesije je već u toku. Završite to plaćanje ili sačekajte njegov ishod.");
    }

    private static String money(BigDecimal amount) {
        DecimalFormatSymbols symbols = new DecimalFormatSymbols(Locale.ROOT);
        symbols.setDecimalSeparator(',');
        symbols.setGroupingSeparator('.');
        return new DecimalFormat("#,##0.00", symbols).format(amount);
    }
}
