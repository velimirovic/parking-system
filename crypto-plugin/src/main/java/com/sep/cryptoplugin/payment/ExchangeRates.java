package com.sep.cryptoplugin.payment;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;

import org.springframework.stereotype.Component;

import com.sep.cryptoplugin.common.PluginProperties;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Cena 1 BTC u valuti porudzbine, u realnom vremenu. */
@Component
@RequiredArgsConstructor
public class ExchangeRates {

    private static final BigDecimal SATS_PER_BTC = BigDecimal.valueOf(100_000_000L);
    /** PSP drzi zakljucanu transakciju dok plugin odgovara, pa se kurs ne trazi za svako placanje posebno. */
    private static final Duration MAX_AGE = Duration.ofSeconds(30);

    private final PluginProperties properties;
    private final ObjectMapper objectMapper;

    private JsonNode rates;
    private Instant fetchedAt = Instant.EPOCH;

    /** @return cena 1 BTC, ili null ako API ne poznaje valutu */
    public synchronized BigDecimal btcPrice(String currency) {
        if (fetchedAt.plus(MAX_AGE).isBefore(Instant.now())) {
            HttpResponse<String> response = HttpCalls.send(HttpRequest.newBuilder(URI.create(properties.exchangeRatesUrl())));
            if (response.statusCode() != 200) {
                throw new ExternalServiceException("Kursna lista je vratila HTTP " + response.statusCode(), null);
            }
            rates = objectMapper.readTree(response.body()).path("data").path("rates");
            fetchedAt = Instant.now();
        }
        String price = rates.path(currency).asString("");
        return price.isEmpty() || new BigDecimal(price).signum() <= 0 ? null : new BigDecimal(price);
    }

    /** Zaokruzuje se navise, pa prodavac nikad ne dobija manje od iznosa porudzbine. */
    static long toSats(BigDecimal amount, BigDecimal btcPrice) {
        return amount.multiply(SATS_PER_BTC).divide(btcPrice, 0, RoundingMode.UP).longValueExact();
    }

    static BigDecimal toBtc(long sats) {
        return BigDecimal.valueOf(sats, 8);
    }
}
