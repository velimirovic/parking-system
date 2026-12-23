package com.sep.parking.notification;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SessionNotificationRepository extends JpaRepository<SessionNotification, UUID> {

    /** Zakljucava zakazano obavestenje, da ga posao za slanje ne posalje dok se pomera. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select n from SessionNotification n
            where n.sessionId = :sessionId and n.status = com.sep.parking.notification.NotificationStatus.SCHEDULED
            """)
    Optional<SessionNotification> lockScheduled(@Param("sessionId") UUID sessionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select n from SessionNotification n
            where n.userId = :userId and n.status = com.sep.parking.notification.NotificationStatus.SCHEDULED
            order by n.id
            """)
    List<SessionNotification> lockScheduledForUser(@Param("userId") UUID userId);

    /** Dospela obavestenja; SKIP LOCKED da vise instanci servisa ne posalje isto obavestenje dvaput. */
    @Query(value = """
            select id from session_notification
            where status = 'SCHEDULED' and notify_at <= :now
            order by notify_at
            limit :batch
            for update skip locked
            """, nativeQuery = true)
    List<UUID> lockDue(@Param("now") Instant now, @Param("batch") int batch);

    @Query("""
            select n from SessionNotification n
            where n.userId = :userId and n.status = com.sep.parking.notification.NotificationStatus.SENT
            order by n.sentAt desc
            """)
    List<SessionNotification> findSent(@Param("userId") UUID userId, Pageable pageable);

    @Query("""
            select count(n) from SessionNotification n
            where n.userId = :userId and n.status = com.sep.parking.notification.NotificationStatus.SENT
              and n.readAt is null
            """)
    long countUnread(@Param("userId") UUID userId);

    @Modifying
    @Query("""
            update SessionNotification n set n.readAt = :now, n.updatedAt = :now
            where n.userId = :userId and n.status = com.sep.parking.notification.NotificationStatus.SENT
              and n.readAt is null and (:id is null or n.id = :id)
            """)
    int markRead(@Param("userId") UUID userId, @Param("id") UUID id, @Param("now") Instant now);
}
