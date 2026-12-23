package com.sep.parking.notification;

import com.sep.parking.extension.ExtensionRules;
import com.sep.parking.notification.NotificationDtos.NotificationResponse;
import com.sep.parking.notification.NotificationDtos.NotificationsResponse;
import com.sep.parking.session.ParkingSession;
import com.sep.parking.session.ParkingSessionRepository;
import com.sep.parking.session.SessionStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Obavestenja prijavljenog korisnika (najnovija prva). */
@Service
public class NotificationService {

    private static final int LIMIT = 20;

    private final SessionNotificationRepository notifications;
    private final ParkingSessionRepository sessions;
    private final Clock clock;

    public NotificationService(SessionNotificationRepository notifications, ParkingSessionRepository sessions,
                               Clock clock) {
        this.notifications = notifications;
        this.sessions = sessions;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public NotificationsResponse list(UUID userId) {
        List<SessionNotification> sent = notifications.findSent(userId, PageRequest.of(0, LIMIT));
        Map<UUID, ParkingSession> byId = sent.isEmpty() ? Map.of()
                : sessions.findWithDetails(sent.stream().map(SessionNotification::getSessionId).distinct().toList())
                        .stream().collect(Collectors.toMap(ParkingSession::getId, Function.identity()));
        Instant now = clock.instant();
        return new NotificationsResponse(notifications.countUnread(userId),
                sent.stream().map(n -> toResponse(n, byId.get(n.getSessionId()), now)).toList());
    }

    /** @param id jedno obavestenje, ili null za sva */
    @Transactional
    public void markRead(UUID userId, UUID id) {
        notifications.markRead(userId, id, clock.instant());
    }

    private static NotificationResponse toResponse(SessionNotification n, ParkingSession s, Instant now) {
        boolean current = s.getStatus() == SessionStatus.ACTIVE && s.getEndsAt().isAfter(now)
                && s.getEndsAt().equals(n.getSessionEndsAt());
        return new NotificationResponse(n.getId(), s.getId(), s.getPlate(), s.getZone().getName(),
                s.getLocation() == null ? null : s.getLocation().getName(), n.getSessionEndsAt(), n.getMessage(),
                n.getSentAt(), n.getReadAt() != null, current, current && ExtensionRules.mayExtend(s, now));
    }
}
