package com.sep.parking.extension;

import com.sep.parking.common.config.ParkingTime;
import com.sep.parking.notification.NotificationScheduler;
import com.sep.parking.session.ParkingSession;
import com.sep.parking.session.ParkingSessionRepository;
import com.sep.parking.session.SessionAudit;
import com.sep.parking.session.SessionStatus;
import com.sep.parking.session.StatusActor;
import com.sep.parking.transaction.PaymentTransaction;
import com.sep.parking.zone.ParkingZone;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Primena potvrdjenog placanja produzenja na sesiju. Poziva je {@code PaymentOutcomeService} u istoj DB
 * transakciji u kojoj je zakljucan red transakcije; ovde se dodatno zakljucava red sesije.
 *
 * <p><b>Pravilo za kasnu potvrdu (specijalni slucaj 7):</b> odlucuje trenutak kada je banka odobrila placanje
 * (ACQUIRER_TIMESTAMP), a ne trenutak kada potvrda stigne do parking sistema.
 * <ul>
 *   <li>odobreno <b>do</b> isteka sesije: produzenje se primenjuje bez rupe (novi kraj = stari kraj + kupljeno
 *       trajanje), i kada potvrda stigne posle isteka. Sesija koju je u medjuvremenu zatvorio posao isteka vraca se
 *       iz EXPIRED u ACTIVE, a oba prelaza ostaju u tragu;</li>
 *   <li>odobreno <b>posle</b> isteka: produzenje se ne primenjuje (kupljeni period je pocinjao na kraju sesije
 *       koja je vec istekla), sesija ostaje EXPIRED, a uplata se oznacava za refundaciju istim nacinom placanja.</li>
 * </ul>
 * Neuspesno, otkazano ili isteklo placanje produzenja nikad ne menja vec placeno vreme.
 */
@Component
public class ExtensionApplier {

    private static final Logger log = LoggerFactory.getLogger(ExtensionApplier.class);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter HHMMSS = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final ParkingSessionRepository sessions;
    private final SessionAudit audit;
    private final NotificationScheduler notifications;

    public ExtensionApplier(ParkingSessionRepository sessions, SessionAudit audit,
                            NotificationScheduler notifications) {
        this.sessions = sessions;
        this.audit = audit;
        this.notifications = notifications;
    }

    /**
     * @return {@code null} ako je produzenje primenjeno, inace razlog zbog kog uplata mora biti refundirana
     */
    public String applyConfirmed(PaymentTransaction tx, StatusActor actor, String source, Instant now) {
        ParkingSession session = sessions.lockById(tx.getSession().getId()).orElseThrow();
        Instant approvedAt = tx.getConfirmedAt();
        Instant paidFrom = tx.getPeriodStartsAt();
        SessionStatus from = session.getStatus();

        if (from != SessionStatus.ACTIVE && from != SessionStatus.EXPIRED) {
            return "Sesija nije aktivna (" + from + ")";
        }
        if (paidFrom == null || !session.getEndsAt().equals(paidFrom)) {
            // ne bi smelo da se desi (jedno otvoreno produzenje po sesiji), ali kupljeni period vise ne odgovara
            return "Kraj sesije je u međuvremenu promenjen";
        }

        if (approvedAt.isAfter(session.getEndsAt())) {
            if (from == SessionStatus.ACTIVE) {
                // posao isteka jos nije stigao do ove sesije
                session.setStatus(SessionStatus.EXPIRED);
                session.setClosedAt(session.getEndsAt());
                notifications.cancel(session.getId());
                audit.record(session, SessionStatus.ACTIVE, null, "SESSION_EXPIRED",
                        "Isteklo plaćeno vreme parkiranja", StatusActor.SYSTEM);
            }
            audit.record(session, SessionStatus.EXPIRED, tx.getId(), "EXTENSION_REJECTED_LATE",
                    "Plaćanje produženja odobreno u " + at(approvedAt, HHMMSS) + ", posle isteka parkinga u "
                            + at(session.getEndsAt(), HHMMSS) + " — produženje se ne primenjuje · " + source,
                    actor);
            log.info("Produzenje {} odbijeno: odobreno {} posle isteka sesije {} ({})", tx.getMerchantOrderId(),
                    approvedAt, session.getId(), session.getEndsAt());
            return "Plaćanje produženja odobreno posle isteka parkinga";
        }

        ParkingZone zone = session.getZone();
        int minutes = tx.getDurationMinutes();
        boolean allowed = zone.isExtensionAllowed()
                && (zone.getMaxExtensions() == null || session.getExtensionCount() < zone.getMaxExtensions())
                && (zone.getMaxTotalMinutes() == null
                        || session.getDurationMinutes() + minutes <= zone.getMaxTotalMinutes());
        if (!allowed) {
            return "Produženje više nije dozvoljeno po pravilima zone";
        }
        if (from == SessionStatus.EXPIRED
                && sessions.existsOtherActive(session.getVehicle().getId(), session.getId(), now, SessionStatus.ACTIVE)) {
            // korisnik je posle isteka kupio novu sesiju za isto vozilo - dve sesije se ne smeju preklapati
            return "Vozilo u međuvremenu ima drugu aktivnu sesiju";
        }

        Instant newEnd = session.getEndsAt().plus(minutes, ChronoUnit.MINUTES);
        session.setEndsAt(newEnd);
        session.setDurationMinutes(session.getDurationMinutes() + minutes);
        session.setAmount(session.getAmount().add(tx.getAmount()));
        session.setExtensionCount(session.getExtensionCount() + 1);
        session.setStatus(SessionStatus.ACTIVE);
        session.setClosedAt(null);

        String detail = (tx.getPaymentMethod() == null ? "" : " (" + tx.getPaymentMethod() + ")")
                + (tx.getGlobalTransactionId() == null ? "" : " · " + tx.getGlobalTransactionId());
        if (from == SessionStatus.EXPIRED) {
            audit.record(session, SessionStatus.EXPIRED, tx.getId(), "SESSION_EXTENDED_AFTER_EXPIRY",
                    "Plaćanje odobreno u " + at(approvedAt, HHMMSS) + ", pre isteka — produženo za " + minutes
                            + " min, novi kraj " + at(newEnd, HHMM) + detail + " · " + source,
                    actor);
        } else {
            audit.record(session, SessionStatus.ACTIVE, tx.getId(), "SESSION_EXTENDED",
                    "Produženo za " + minutes + " min, novi kraj " + at(newEnd, HHMM) + detail + " · " + source,
                    actor);
        }
        if (!newEnd.isAfter(now)) {
            // potvrda je stigla toliko kasno da je i produzeno vreme proslo
            session.setStatus(SessionStatus.EXPIRED);
            session.setClosedAt(newEnd);
            notifications.cancel(session.getId());
            audit.record(session, SessionStatus.ACTIVE, null, "SESSION_EXPIRED", "Isteklo plaćeno vreme parkiranja",
                    StatusActor.SYSTEM);
        } else {
            // zakazano obavestenje o isteku prelazi na novi kraj
            notifications.schedule(session);
        }
        log.info("Sesija {} produzena za {} min do {} (nalog {})", session.getId(), minutes, newEnd,
                tx.getMerchantOrderId());
        return null;
    }

    /** Placanje produzenja nije uspelo - sesija i vec placeno vreme ostaju nepromenjeni, menja se samo trag. */
    public void recordFailure(PaymentTransaction tx, String event, String note, StatusActor actor) {
        ParkingSession session = tx.getSession();
        audit.record(session, session.getStatus(), tx.getId(), event,
                note + " — plaćeno vreme ostaje nepromenjeno", actor);
    }

    private static String at(Instant instant, DateTimeFormatter format) {
        return format.format(instant.atZone(ParkingTime.ZONE));
    }
}
