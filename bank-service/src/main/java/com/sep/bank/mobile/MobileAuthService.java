package com.sep.bank.mobile;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.sep.bank.common.config.MobileProperties;
import com.sep.bank.common.crypto.Hashing;
import com.sep.bank.common.exception.ApiException;
import com.sep.bank.customer.BankCustomer;
import com.sep.bank.customer.BankCustomerRepository;
import com.sep.bank.mobile.MobileDtos.LoginResponse;

import lombok.extern.slf4j.Slf4j;

/**
 * Prijava klijenata banke u mobilnu aplikaciju (PCI DSS zahtev 8):
 * <ul>
 *   <li>lozinka se proverava BCrypt-om; poruka o grešci ne otkriva da li korisnik postoji</li>
 *   <li>posle {@code max-failed-attempts} uzastopnih neuspeha nalog se zaključava na {@code lock-minutes}</li>
 *   <li>token je 256 bita slučajnosti, u bazi se čuva samo njegov SHA-256</li>
 *   <li>sesija ističe posle {@code idle-minutes} neaktivnosti, najkasnije {@code max-hours} od prijave</li>
 * </ul>
 */
@Slf4j
@Service
public class MobileAuthService {

    private static final String INVALID = "Pogrešno korisničko ime ili lozinka.";

    private final BankCustomerRepository customerRepository;
    private final MobileSessionRepository sessionRepository;
    private final PasswordEncoder passwordEncoder;
    private final MobileProperties properties;
    private final SecureRandom random = new SecureRandom();
    /** Hash koji se proverava i kada korisnik ne postoji, da trajanje odgovora ne otkrije postojanje naloga. */
    private final String dummyHash;

    public MobileAuthService(BankCustomerRepository customerRepository, MobileSessionRepository sessionRepository,
                             PasswordEncoder passwordEncoder, MobileProperties properties) {
        this.customerRepository = customerRepository;
        this.sessionRepository = sessionRepository;
        this.passwordEncoder = passwordEncoder;
        this.properties = properties;
        this.dummyHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    @Transactional(noRollbackFor = ApiException.class)
    public LoginResponse login(String username, String password, String remoteAddr) {
        String name = username == null ? "" : username.trim().toLowerCase();
        Optional<BankCustomer> found = name.isEmpty() ? Optional.empty() : customerRepository.findByUsername(name);
        if (found.isEmpty()) {
            passwordEncoder.matches(password == null ? "" : password, dummyHash);
            log.warn("Mobilna prijava: nepoznat korisnik sa {}", remoteAddr);
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", INVALID);
        }
        BankCustomer customer = found.get();
        Instant now = Instant.now();
        if (customer.getLockedUntil() != null && now.isBefore(customer.getLockedUntil())) {
            log.warn("Mobilna prijava: zaključan nalog {} sa {}", customer.getUsername(), remoteAddr);
            throw new ApiException(HttpStatus.LOCKED, "ACCOUNT_LOCKED",
                    "Nalog je privremeno zaključan zbog više neuspešnih prijava. Pokušajte kasnije.");
        }
        if (password == null || !passwordEncoder.matches(password, customer.getPasswordHash())) {
            int attempts = customer.getFailedLoginAttempts() + 1;
            customer.setFailedLoginAttempts(attempts);
            if (attempts >= properties.maxFailedAttempts()) {
                customer.setFailedLoginAttempts(0);
                customer.setLockedUntil(now.plus(Duration.ofMinutes(properties.lockMinutes())));
                log.warn("Mobilna prijava: nalog {} zaključan posle {} neuspešnih pokušaja", customer.getUsername(), attempts);
            } else {
                log.warn("Mobilna prijava: pogrešna lozinka za {} sa {} ({}. pokušaj)", customer.getUsername(),
                        remoteAddr, attempts);
            }
            customerRepository.save(customer);
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", INVALID);
        }
        customer.setFailedLoginAttempts(0);
        customer.setLockedUntil(null);
        customerRepository.save(customer);

        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        MobileSession session = new MobileSession();
        session.setTokenHash(Hashing.sha256Hex(token));
        session.setCustomerId(customer.getId());
        session.setCreatedAt(now);
        session.setLastUsedAt(now);
        session.setExpiresAt(now.plus(Duration.ofHours(properties.maxHours())));
        sessionRepository.save(session);
        log.info("Mobilna prijava: {} sa {}", customer.getUsername(), remoteAddr);
        return new LoginResponse(token, customer.getFullName(), customer.getUsername(), properties.idleMinutes());
    }

    /** @return ID klijenta za važeći token (i produžava sesiju), ili empty */
    @Transactional
    public Optional<UUID> authenticate(String token) {
        if (token == null || token.isBlank() || token.length() > 100) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        return sessionRepository.findByTokenHash(Hashing.sha256Hex(token))
                .filter(s -> s.getRevokedAt() == null && now.isBefore(s.getExpiresAt())
                        && now.isBefore(s.getLastUsedAt().plus(Duration.ofMinutes(properties.idleMinutes()))))
                .map(s -> {
                    s.setLastUsedAt(now);
                    return s.getCustomerId();
                });
    }

    @Transactional
    public void logout(String token) {
        if (token == null) {
            return;
        }
        sessionRepository.findByTokenHash(Hashing.sha256Hex(token)).ifPresent(s -> {
            if (s.getRevokedAt() == null) {
                s.setRevokedAt(Instant.now());
            }
        });
    }
}
