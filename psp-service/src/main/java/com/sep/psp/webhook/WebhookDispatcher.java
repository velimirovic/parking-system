package com.sep.psp.webhook;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sep.psp.common.crypto.AesGcmEncryptor;
import com.sep.psp.common.crypto.Hmac;
import com.sep.psp.merchant.Merchant;
import com.sep.psp.merchant.MerchantRepository;
import com.sep.psp.transaction.PspTransactionRepository;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/**
 * Isporuka webhook-ova iz outbox-a (WEBHOOK_DELIVERY) klijentima PSP-a.
 *
 * <p>Svaki klijent ima najvise {@link #MAX_PER_MERCHANT} istovremenih slanja, u sopstvenim nitima. Spor endpoint
 * jednog klijenta zauzima samo njegova mesta, pa ostali dobijaju obavestenja bez cekanja (test performansi 3).
 *
 * <p>Zapisi se preuzimaju sa {@code FOR UPDATE SKIP LOCKED} i "zakupljuju" pomeranjem next_attempt_at,
 * pa vise instanci PSP-a moze da radi istovremeno bez duplog slanja istog zapisa. Ako instanca padne
 * usred slanja, zakup istekne i druga instanca ponovi isporuku (klijent obradjuje webhook idempotentno).
 * Neuspesno slanje se ponavlja sa eksponencijalnim razmakom do max_attempts.
 *
 * <p>Zahtev je potpisan zaglavljima {@code X-Psp-Timestamp} i {@code X-Psp-Signature}
 * (HMAC-SHA256 kanonskog zahteva webhook tajnom klijenta, path = putanja webhook URL-a).
 */
@Slf4j
@Component
public class WebhookDispatcher {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_PER_MERCHANT = 8;
    private static final int LEASE_SECONDS = 60;
    private static final long MAX_BACKOFF_SECONDS = 3600;

    private final JdbcTemplate jdbc;
    private final WebhookDeliveryRepository repository;
    private final PspTransactionRepository transactionRepository;
    private final MerchantRepository merchantRepository;
    private final AesGcmEncryptor encryptor;
    private final TransactionTemplate tx;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    // broj niti ogranicava MAX_PER_MERCHANT, pa pool nema svoj limit koji bi spor klijent mogao da potrosi
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Map<UUID, AtomicInteger> workers = new ConcurrentHashMap<>();

    public WebhookDispatcher(JdbcTemplate jdbc, WebhookDeliveryRepository repository,
                             PspTransactionRepository transactionRepository, MerchantRepository merchantRepository,
                             AesGcmEncryptor encryptor, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.transactionRepository = transactionRepository;
        this.merchantRepository = merchantRepository;
        this.encryptor = encryptor;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /** Pokrece slanje za klijente koji imaju dospele webhook-ove; ne ceka da se slanje zavrsi. */
    @Scheduled(fixedDelay = 500, initialDelay = 10_000)
    public void dispatch() {
        jdbc.query("""
                select t.merchant_id, count(*) as due
                  from webhook_delivery d join psp_transaction t on t.id = d.transaction_id
                 where d.status = 'PENDING' and not d.simulated and d.next_attempt_at <= now()
                 group by t.merchant_id
                """, (RowCallbackHandler) row -> startWorkers(row.getObject("merchant_id", UUID.class), row.getInt("due")));
    }

    private void startWorkers(UUID merchantId, int due) {
        AtomicInteger active = workers.computeIfAbsent(merchantId, id -> new AtomicInteger());
        // nove radnike pokrece samo nit rasporedjivaca, pa provera i uvecanje ne moraju biti jedna operacija
        while (active.get() < Math.min(MAX_PER_MERCHANT, due)) {
            active.incrementAndGet();
            executor.execute(() -> {
                try {
                    for (UUID id = lease(merchantId); id != null && !executor.isShutdown(); id = lease(merchantId)) {
                        deliver(id);
                    }
                } catch (RuntimeException e) {
                    log.warn("Slanje webhook-ova klijentu {} je prekinuto: {}", merchantId, e.toString());
                } finally {
                    active.decrementAndGet();
                }
            });
        }
    }

    /** Preuzima jedan dospeo webhook klijenta, ili null ako ih vise nema. */
    private UUID lease(UUID merchantId) {
        return jdbc.queryForList("""
                update webhook_delivery
                   set next_attempt_at = now() + make_interval(secs => ?)
                 where id = (select d.id
                               from webhook_delivery d join psp_transaction t on t.id = d.transaction_id
                              where d.status = 'PENDING' and not d.simulated and d.next_attempt_at <= now()
                                and t.merchant_id = ?
                              order by d.next_attempt_at
                              limit 1
                              for update of d skip locked)
                returning id
                """, UUID.class, LEASE_SECONDS, merchantId).stream().findFirst().orElse(null);
    }

    private void deliver(UUID deliveryId) {
        WebhookDelivery delivery = repository.findById(deliveryId).orElse(null);
        if (delivery == null || delivery.getStatus() != WebhookStatus.PENDING) {
            return;
        }
        Merchant merchant = transactionRepository.findById(delivery.getTransactionId())
                .flatMap(t -> merchantRepository.findById(t.getMerchantId())).orElse(null);
        Integer httpStatus = null;
        long started = System.nanoTime();
        if (merchant != null && merchant.getWebhookUrl() != null) {
            try {
                URI uri = URI.create(merchant.getWebhookUrl());
                String timestamp = String.valueOf(Instant.now().getEpochSecond());
                String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
                String signature = Hmac.sha256Hex(encryptor.decrypt(merchant.getWebhookSecretEncrypted()),
                        Hmac.canonicalRequest(timestamp, "POST", path, delivery.getPayload()));
                httpStatus = client.send(HttpRequest.newBuilder(uri)
                        .timeout(TIMEOUT)
                        .header("Content-Type", "application/json")
                        .header("X-Psp-Event", delivery.getEventType())
                        .header("X-Psp-Delivery", delivery.getId().toString())
                        .header("X-Psp-Timestamp", timestamp)
                        .header("X-Psp-Signature", signature)
                        .POST(HttpRequest.BodyPublishers.ofString(delivery.getPayload()))
                        .build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.debug("Webhook {} nije isporucen: {}", deliveryId, e.toString());
            }
        }
        int durationMs = (int) ((System.nanoTime() - started) / 1_000_000);
        Integer code = httpStatus;
        tx.executeWithoutResult(status -> repository.findById(deliveryId).ifPresent(d -> {
            if (d.getStatus() != WebhookStatus.PENDING) {
                return;
            }
            d.setAttemptCount(d.getAttemptCount() + 1);
            d.setLastHttpStatus(code);
            d.setLastDurationMs(durationMs);
            if (code != null && code / 100 == 2) {
                d.setStatus(WebhookStatus.DELIVERED);
                d.setNextAttemptAt(null);
            } else if (d.getAttemptCount() >= d.getMaxAttempts()) {
                d.setStatus(WebhookStatus.FAILED);
                d.setNextAttemptAt(null);
                log.warn("Webhook {} za transakciju {} nije isporucen posle {} pokusaja", d.getId(),
                        d.getTransactionId(), d.getAttemptCount());
            } else {
                long backoff = Math.min(MAX_BACKOFF_SECONDS, 5L << Math.min(d.getAttemptCount(), 10));
                d.setNextAttemptAt(Instant.now().plusSeconds(backoff));
            }
            repository.save(d);
        }));
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
    }
}
