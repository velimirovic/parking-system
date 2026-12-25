package com.sep.parking.notification;

import com.sep.parking.common.config.ParkingTime;
import com.sep.parking.session.ParkingSession;
import com.sep.parking.session.ParkingSessionRepository;
import com.sep.parking.session.SessionStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Salje dospela obavestenja o isteku. Obavestenje se salje samo ako sesija jos traje i istice bas u
 * vreme na koje se odnosi; u suprotnom se otkazuje. Poslato obavestenje aplikacija prikazuje
 * korisniku (GET /notifications).
 */
@Component
public class NotificationJob {

    private static final Logger log = LoggerFactory.getLogger(NotificationJob.class);
    private static final int BATCH = 100;
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    private final SessionNotificationRepository notifications;
    private final ParkingSessionRepository sessions;
    private final TransactionTemplate tx;
    private final Clock clock;

    public NotificationJob(SessionNotificationRepository notifications, ParkingSessionRepository sessions,
                           TransactionTemplate tx, Clock clock) {
        this.notifications = notifications;
        this.sessions = sessions;
        this.tx = tx;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.notifications.interval-millis:10000}",
            initialDelayString = "${app.notifications.interval-millis:10000}")
    public void sendDue() {
        Integer sent = tx.execute(s -> {
            Instant now = clock.instant();
            int count = 0;
            List<UUID> due = notifications.lockDue(now, BATCH);
            for (SessionNotification n : notifications.findAllById(due)) {
                if (deliver(n, sessions.findById(n.getSessionId()).orElse(null), now)) count++;
            }
            return count;
        });
        if (sent != null && sent > 0) {
            log.info("Poslato {} obavestenja o isteku parkinga", sent);
        }
    }

    static boolean deliver(SessionNotification n, ParkingSession session, Instant now) {
        boolean relevant = session != null && session.getStatus() == SessionStatus.ACTIVE
                && session.getEndsAt().isAfter(now) && session.getEndsAt().equals(n.getSessionEndsAt());
        if (!relevant) {
            n.setStatus(NotificationStatus.CANCELLED);
            return false;
        }
        n.setStatus(NotificationStatus.SENT);
        n.setSentAt(now);
        n.setMessage(message(session));
        return true;
    }

    /** Vozilo, zona ili lokacija i vreme isteka. */
    static String message(ParkingSession session) {
        String text = "Vozilo " + session.getPlate() + " · " + session.getZone().getName()
                + (session.getLocation() == null ? "" : ", " + session.getLocation().getName())
                + " · parking ističe u " + HHMM.format(session.getEndsAt().atZone(ParkingTime.ZONE));
        return text.length() > 300 ? text.substring(0, 300) : text;
    }
}
