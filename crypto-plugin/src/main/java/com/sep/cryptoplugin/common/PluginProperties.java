package com.sep.cryptoplugin.common;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param checkoutBaseUrl  javna adresa PSP frontenda; kupac se salje na {base}/placanje/{id}/kripto
 * @param network          naziv mreze za prikaz kupcu (adrese i potpisi su uvek testnet)
 * @param walletSeed       tajna novcanika (hex, najmanje 16 bajtova); iz nje se izvode sve adrese i kljucevi
 * @param rateLockMinutes  koliko dugo vazi kurs; nikad duze od roka PSP transakcije
 * @param minAmountSats    manji iznos mreza ne prenosi ili se ne bi mogao vratiti (dust + naknada)
 */
@ConfigurationProperties(prefix = "app.plugin")
public record PluginProperties(
        String pspSharedSecret,
        String coreBaseUrl,
        String checkoutBaseUrl,
        String mempoolBaseUrl,
        String exchangeRatesUrl,
        String network,
        String walletSeed,
        int maxClockSkewSeconds,
        int rateLockMinutes,
        int requiredConfirmations,
        int pollSeconds,
        long minAmountSats) {

    public static String trimSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
