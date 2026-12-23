package com.sep.parking.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sep.parking.session.ParkingSession;
import com.sep.parking.session.SessionStatus;
import com.sep.parking.user.User;
import com.sep.parking.zone.ParkingLocation;
import com.sep.parking.zone.ParkingZone;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class NotificationTest {

    private static final Instant NOW = Instant.parse("2026-12-22T11:00:00Z");

    private final SessionNotificationRepository repository = mock(SessionNotificationRepository.class);
    private final NotificationScheduler scheduler = new NotificationScheduler(repository,
            Clock.fixed(NOW, ZoneOffset.UTC));
    private ParkingSession session;

    @BeforeEach
    void setUp() {
        User user = new User();
        user.setId(UUID.randomUUID());
        user.setNotifyBeforeMinutes(5);
        ParkingZone zone = new ParkingZone();
        zone.setName("Zona 3 — Zelena");
        ParkingLocation location = new ParkingLocation();
        location.setName("Spens");
        session = new ParkingSession();
        session.setId(UUID.randomUUID());
        session.setUser(user);
        session.setZone(zone);
        session.setLocation(location);
        session.setPlate("NS 123-AB");
        session.setStatus(SessionStatus.ACTIVE);
        session.setEndsAt(NOW.plusSeconds(3600));
        when(repository.lockScheduled(any())).thenReturn(Optional.empty());
    }

    private SessionNotification saved() {
        ArgumentCaptor<SessionNotification> captor = ArgumentCaptor.forClass(SessionNotification.class);
        verify(repository).save(captor.capture());
        return captor.getValue();
    }

    @Test
    void scheduledBeforeExpiryByUserPreference() {
        scheduler.schedule(session);
        assertThat(saved().getNotifyAt()).isEqualTo(session.getEndsAt().minusSeconds(300));
    }

    @Test
    void extensionMovesTheSameNotification() {
        SessionNotification existing = new SessionNotification();
        existing.setId(UUID.randomUUID());
        existing.setNotifyAt(NOW.plusSeconds(60));
        when(repository.lockScheduled(session.getId())).thenReturn(Optional.of(existing));
        session.setEndsAt(NOW.plusSeconds(7200));

        scheduler.schedule(session);

        assertThat(saved()).isSameAs(existing);
        assertThat(existing.getSessionEndsAt()).isEqualTo(session.getEndsAt());
        assertThat(existing.getNotifyAt()).isEqualTo(session.getEndsAt().minusSeconds(300));
    }

    @Test
    void preferenceChangeAppliesToRunningSessionsAndNeverSchedulesInThePast() {
        SessionNotification later = notification(NOW.plusSeconds(3600));
        SessionNotification soon = notification(NOW.plusSeconds(600));
        when(repository.lockScheduledForUser(any())).thenReturn(List.of(later, soon));

        scheduler.rescheduleForUser(session.getUser().getId(), 30);

        assertThat(later.getNotifyAt()).isEqualTo(NOW.plusSeconds(1800));
        assertThat(soon.getNotifyAt()).isEqualTo(NOW);
    }

    @Test
    void messageHasVehicleLocationAndExpiry() {
        SessionNotification n = notification(session.getEndsAt());
        assertThat(NotificationJob.deliver(n, session, NOW)).isTrue();
        assertThat(n.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(n.getMessage()).isEqualTo("Vozilo NS 123-AB · Zona 3 — Zelena, Spens · parking ističe u 13:00");
    }

    @Test
    void outdatedNotificationIsNotSent() {
        SessionNotification n = notification(session.getEndsAt().minusSeconds(1800));
        assertThat(NotificationJob.deliver(n, session, NOW)).isFalse();
        assertThat(n.getStatus()).isEqualTo(NotificationStatus.CANCELLED);
    }

    private static SessionNotification notification(Instant endsAt) {
        SessionNotification n = new SessionNotification();
        n.setId(UUID.randomUUID());
        n.setStatus(NotificationStatus.SCHEDULED);
        n.setSessionEndsAt(endsAt);
        return n;
    }
}
