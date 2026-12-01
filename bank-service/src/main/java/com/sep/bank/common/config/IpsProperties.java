package com.sep.bank.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param qrTtlMinutes koliko dugo važi IPS QR kod (jedan kod = jedna transakcija, kao forma za karticu)
 */
@ConfigurationProperties(prefix = "app.ips")
public record IpsProperties(int qrTtlMinutes) {
}
