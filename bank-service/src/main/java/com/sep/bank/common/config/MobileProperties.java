package com.sep.bank.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Prijava u mobilnu aplikaciju banke.
 *
 * @param idleMinutes       sesija ističe posle ovoliko minuta neaktivnosti (PCI DSS 8.2.8)
 * @param maxHours          najduže trajanje sesije od prijave
 * @param maxFailedAttempts broj uzastopnih neuspešnih prijava posle kog se nalog zaključava (PCI DSS 8.3.4)
 * @param lockMinutes       trajanje zaključavanja
 */
@ConfigurationProperties(prefix = "app.mobile")
public record MobileProperties(int idleMinutes, int maxHours, int maxFailedAttempts, int lockMinutes) {
}
