package com.sep.parking.notification;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class NotificationDtos {

    private NotificationDtos() {
    }

    /**
     * @param current   da li se obavestenje odnosi na trenutno vreme isteka aktivne sesije
     * @param canExtend da li korisnik iz obavestenja moze pokrenuti produzenje
     */
    public record NotificationResponse(UUID id, UUID sessionId, String plate, String zoneName, String locationName,
                                       Instant sessionEndsAt, String message, Instant sentAt, boolean read,
                                       boolean current, boolean canExtend) {
    }

    public record NotificationsResponse(long unread, List<NotificationResponse> items) {
    }
}
