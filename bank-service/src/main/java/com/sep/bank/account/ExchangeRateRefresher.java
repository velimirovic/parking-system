package com.sep.bank.account;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * Kursna lista banke u realnom vremenu. Specifikacija traži preračun u dinare "po kursu banke koju aplikacija
 * simulira", a ako API te banke ne postoji, bilo koji API sa kursom u realnom vremenu. Banka zato periodično
 * preuzima srednji kurs ({@code app.exchange-rates.url}, podrazumevano open.er-api.com, bez API ključa) i
 * upisuje ga u svoju kursnu listu. Pre svakog QR plaćanja kurs se osvežava ako je stariji od
 * {@code max-age-minutes}. Ako API nije dostupan, koristi se poslednji upisan kurs.
 */
@Slf4j
@Component
public class ExchangeRateRefresher {

    private final ExchangeRateRepository repository;
    private final ObjectMapper objectMapper;
    private final Settings settings;
    private final TransactionTemplate tx;
    private final ReentrantLock lock = new ReentrantLock();
    /** Posle neuspelog preuzimanja plaćanja ne čekaju ponovo na API (kratka pauza pre sledećeg pokušaja). */
    private volatile Instant retryAfter = Instant.EPOCH;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public ExchangeRateRefresher(ExchangeRateRepository repository, ObjectMapper objectMapper, Settings settings,
                                 PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.settings = settings;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /** Prvo preuzimanje odmah po pokretanju, zatim na {@code refresh-minutes}. */
    @Scheduled(initialDelay = 0, fixedDelayString = "${app.exchange-rates.refresh-minutes:30}", timeUnit = TimeUnit.MINUTES)
    public void scheduledRefresh() {
        refresh();
    }

    /**
     * Osvežava kurs ako je stariji od dozvoljenog ili još nije preuzet sa API-ja (početna kursna lista).
     * Ne baca izuzetak - u najgorem slučaju ostaje poslednji upisan kurs.
     */
    public void ensureFresh() {
        if (Instant.now().isBefore(retryAfter)) {
            return;
        }
        Instant limit = Instant.now().minus(Duration.ofMinutes(settings.maxAgeMinutes()));
        String source = host();
        boolean stale = repository.findAll().stream()
                .anyMatch(r -> !"RSD".equals(r.getCurrency())
                        && (r.getUpdatedAt().isBefore(limit) || !source.equals(r.getSource())));
        if (stale) {
            refresh();
        }
    }

    /** @return true ako je kursna lista osvežena */
    public boolean refresh() {
        if (!settings.enabled() || !lock.tryLock()) {
            return false;
        }
        boolean ok = false;
        try {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(settings.url()))
                    .timeout(Duration.ofSeconds(settings.timeoutSeconds()))
                    .header("Accept", "application/json")
                    .GET()
                    .build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                log.warn("Kursna lista nije preuzeta: HTTP {}", response.statusCode());
                return false;
            }
            RatesResponse body = objectMapper.readValue(response.body(), RatesResponse.class);
            if (body == null || body.rates() == null || !"success".equalsIgnoreCase(body.result())) {
                log.warn("Kursna lista nije preuzeta: neočekivan odgovor");
                return false;
            }
            List<String> updated = tx.execute(status -> apply(body.rates()));
            log.info("Kursna lista osvežena iz {} ({})", host(), String.join(", ", updated));
            ok = true;
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.warn("Kursna lista nije preuzeta ({}), koristi se poslednji kurs: {}", host(), e.toString());
            return false;
        } finally {
            retryAfter = ok ? Instant.EPOCH : Instant.now().plusSeconds(60);
            lock.unlock();
        }
    }

    /**
     * API vraća koliko jedinica valute vredi 1 RSD; banka čuva obrnuto (koliko dinara vredi 1 jedinica).
     * Osvežavaju se samo valute koje banka već podržava.
     */
    private List<String> apply(Map<String, BigDecimal> perRsd) {
        Instant now = Instant.now();
        return repository.findAll().stream()
                .filter(rate -> !"RSD".equals(rate.getCurrency()))
                .filter(rate -> perRsd.get(rate.getCurrency()) != null && perRsd.get(rate.getCurrency()).signum() > 0)
                .map(rate -> {
                    BigDecimal value = BigDecimal.ONE.divide(perRsd.get(rate.getCurrency()), 6, RoundingMode.HALF_UP);
                    rate.setRateToRsd(value);
                    rate.setUpdatedAt(now);
                    rate.setSource(host());
                    repository.save(rate);
                    return rate.getCurrency() + "=" + value.toPlainString();
                })
                .toList();
    }

    private String host() {
        try {
            return URI.create(settings.url()).getHost();
        } catch (IllegalArgumentException e) {
            return "api";
        }
    }

    record RatesResponse(String result, Map<String, BigDecimal> rates) {
    }

    /**
     * @param enabled        da li se kurs preuzima sa API-ja (false = samo kursna lista iz baze)
     * @param url            API sa kursom u odnosu na RSD
     * @param refreshMinutes koliko često se kurs osvežava u pozadini
     * @param maxAgeMinutes  najstariji kurs koji se koristi za QR plaćanje bez pokušaja osvežavanja
     * @param timeoutSeconds koliko se čeka na API (plaćanje ne sme dugo da čeka)
     */
    @ConfigurationProperties(prefix = "app.exchange-rates")
    public record Settings(boolean enabled, String url, int refreshMinutes, int maxAgeMinutes, int timeoutSeconds) {
    }
}
