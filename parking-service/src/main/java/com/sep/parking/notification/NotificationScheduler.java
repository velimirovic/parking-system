package com.sep.parking.notification;

import com.sep.parking.session.ParkingSession;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Zakazuje obavestenje o isteku: vreme isteka minus vreme koje je korisnik izabrao (podrazumevano 5 min).
 * Poziva se u istoj DB transakciji u kojoj se sesija aktivira, produzava ili zatvara, pa zakazano obavestenje
 * uvek odgovara stvarnom vremenu isteka.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class NotificationScheduler {

    private final SessionNotificationRepository notifications;
    private final Clock clock;

    public NotificationScheduler(SessionNotificationRepository notifications, Clock clock) {
        this.notifications = notifications;
        this.clock = clock;
    }

    /**
     * Zakazuje obavestenje ili pomera vec zakazano na novo vreme isteka. Ako je obavestenje za staro vreme
     * vec poslato, za novo se zakazuje sledece.
     */
    public void schedule(ParkingSession session) {
        SessionNotification n = notifications.lockScheduled(session.getId()).orElseGet(() -> {
            SessionNotification created = new SessionNotification();
            created.setId(UUID.randomUUID());
            created.setSessionId(session.getId());
            created.setUserId(session.getUser().getId());
            created.setStatus(NotificationStatus.SCHEDULED);
            return created;
        });
        n.setSessionEndsAt(session.getEndsAt());
        n.setNotifyAt(notifyAt(session.getEndsAt(), session.getUser().getNotifyBeforeMinutes(), clock.instant()));
        notifications.save(n);
    }

    public void cancel(UUID sessionId) {
        notifications.lockScheduled(sessionId).ifPresent(n -> n.setStatus(NotificationStatus.CANCELLED));
    }

    /** Korisnik je promenio vreme obavestenja: vazi i za sesije koje su vec u toku. */
    public void rescheduleForUser(UUID userId, int notifyBeforeMinutes) {
        Instant now = clock.instant();
        notifications.lockScheduledForUser(userId)
                .forEach(n -> n.setNotifyAt(notifyAt(n.getSessionEndsAt(), notifyBeforeMinutes, now)));
    }

    static Instant notifyAt(Instant endsAt, int beforeMinutes, Instant now) {
        Instant at = endsAt.minus(Duration.ofMinutes(beforeMinutes));
        return at.isBefore(now) ? now : at;
    }
}
