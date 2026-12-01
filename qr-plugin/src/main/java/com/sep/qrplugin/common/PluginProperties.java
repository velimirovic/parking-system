package com.sep.qrplugin.common;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param statusPollSeconds            koliko često se proverava status otvorenog QR plaćanja kod banke
 * @param statusPollAfterExpirySeconds razmak provere posle isteka QR koda (banka tada zatvara zahtev)
 */
@ConfigurationProperties(prefix = "app.plugin")
public record PluginProperties(
        String pspSharedSecret,
        String coreBaseUrl,
        String publicBaseUrl,
        String bankBaseUrl,
        String bankHmacSecret,
        int maxClockSkewSeconds,
        int statusPollSeconds,
        int statusPollAfterExpirySeconds) {

    public static String trimSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
