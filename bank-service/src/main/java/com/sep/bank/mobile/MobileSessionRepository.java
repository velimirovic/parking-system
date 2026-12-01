package com.sep.bank.mobile;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface MobileSessionRepository extends JpaRepository<MobileSession, UUID> {

    Optional<MobileSession> findByTokenHash(String tokenHash);
}
