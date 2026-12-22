package com.sep.psp.plugin;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sep.psp.plugin.PaymentPluginClient.PluginUnavailableException;
import com.sep.psp.plugin.PluginDtos.PluginResult;
import com.sep.psp.transaction.PspTransaction;
import com.sep.psp.transaction.PspTransactionRepository;
import com.sep.psp.transaction.TransactionStatus;
import com.sep.psp.transaction.TransactionStatusService;

import lombok.extern.slf4j.Slf4j;

/**
 * Rezervni mehanizam PSP Core-a za transakcije bez konacnog statusa (specijalni slucajevi 2, 3 i 5).
 * <ul>
 *   <li><b>PENDING</b> (kupac je kod banke): ako rezultat plugin-a ne stigne, Core sam pita plugin
 *       ({@code GET /payments/{id}}). Rezultat ide kroz isti {@link PluginResultService} kao obavestenje plugin-a.
 *       Pokriva otkaz Core-a ili plugin-a, mrezu i izgubljeno obavestenje;</li>
 *   <li><b>INIT</b> (kupac nije izabrao metodu ili je zatvorio tab): posle roka checkout-a transakcija postaje
 *       EXPIRED i klijent dobija webhook, bez cekanja da neko otvori checkout ili pita za status.</li>
 * </ul>
 * Redovi se "zakupljuju" ({@code FOR UPDATE SKIP LOCKED}), pa vise instanci PSP-a ne proverava istu transakciju.
 */
@Slf4j
@Component
public class PendingTransactionChecker {

    private static final int BATCH = 50;
    /** Plugin koji ne poznaje placanje ovoliko posle isteka roka: transakcija se zatvara kao ERROR. */
    private static final Duration UNKNOWN_AT_PLUGIN_GRACE = Duration.ofMinutes(30);

    private final JdbcTemplate jdbc;
    private final PspTransactionRepository repository;
    private final PaymentPluginClient pluginClient;
    private final PluginResultService resultService;
    private final TransactionStatusService statusService;
    private final TransactionTemplate tx;
    private final long minAgeSeconds;
    private final long recheckSeconds;

    public PendingTransactionChecker(JdbcTemplate jdbc, PspTransactionRepository repository,
                                     PaymentPluginClient pluginClient, PluginResultService resultService,
                                     TransactionStatusService statusService, PlatformTransactionManager transactionManager,
                                     @Value("${app.payment.status-check.min-age-seconds:60}") long minAgeSeconds,
                                     @Value("${app.payment.status-check.recheck-seconds:60}") long recheckSeconds) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.pluginClient = pluginClient;
        this.resultService = resultService;
        this.statusService = statusService;
        this.tx = new TransactionTemplate(transactionManager);
        this.minAgeSeconds = minAgeSeconds;
        this.recheckSeconds = recheckSeconds;
    }

    @Scheduled(fixedDelayString = "${app.payment.status-check.interval-millis:20000}", initialDelay = 15_000)
    public void run() {
        expireAbandonedCheckouts();
        checkPendingAtPlugins();
    }

    /** INIT transakcije kojima je istekao rok za izbor metode. */
    void expireAbandonedCheckouts() {
        List<UUID> due = jdbc.queryForList("""
                select id from psp_transaction
                 where status = 'INIT' and expires_at < now()
                 order by expires_at
                 limit ?
                """, UUID.class, BATCH);
        for (UUID id : due) {
            try {
                tx.executeWithoutResult(s -> repository.findByIdForUpdate(id).ifPresent(statusService::expireIfDue));
            } catch (RuntimeException e) {
                log.warn("Istek transakcije {} nije upisan: {}", id, e.toString());
            }
        }
    }

    /** PENDING transakcije bez rezultata plugin-a: provera statusa kod plugin-a. */
    void checkPendingAtPlugins() {
        List<UUID> leased = tx.execute(s -> jdbc.queryForList("""
                update psp_transaction
                   set last_plugin_check_at = now(), plugin_check_attempts = plugin_check_attempts + 1
                 where id in (select id from psp_transaction
                               where status = 'PENDING' and payment_method_id is not null
                                 and updated_at < now() - make_interval(secs => ?)
                                 and (last_plugin_check_at is null
                                      or last_plugin_check_at < now() - make_interval(secs => ?))
                               order by last_plugin_check_at nulls first, updated_at
                               limit ?
                               for update skip locked)
                returning id
                """, UUID.class, minAgeSeconds, recheckSeconds, BATCH));
        if (leased == null) {
            return;
        }
        for (UUID id : leased) {
            try {
                check(id);
            } catch (RuntimeException e) {
                log.warn("Provera statusa transakcije {} nije uspela: {}", id, e.toString());
            }
        }
    }

    private void check(UUID id) {
        PspTransaction t = tx.execute(s -> repository.findById(id)
                .map(found -> {
                    found.getPaymentMethod().getCode(); // ucitavanje metode u transakciji
                    return found;
                })
                .orElse(null));
        if (t == null || t.getStatus() != TransactionStatus.PENDING) {
            return;
        }
        String code = t.getPaymentMethod().getCode();
        Optional<PluginResult> result;
        try {
            result = pluginClient.status(t.getPaymentMethod(), id);
        } catch (PluginUnavailableException e) {
            log.info("Provera statusa {} odlozena - plugin {} nije dostupan", id, code);
            return;
        }
        if (result.isEmpty()) {
            closeUnknownAtPlugin(id, code, t.getExpiresAt());
            return;
        }
        if (resultService.apply(code, result.get(), "provera statusa kod plugin-a")) {
            log.info("Transakcija {} zatvorena proverom statusa kod plugin-a {}: {}", id, code, result.get().status());
        }
    }

    /** Plugin ne zna za placanje (npr. izgubljeni podaci): posle roka i dodatne pauze transakcija je ERROR. */
    private void closeUnknownAtPlugin(UUID id, String code, Instant expiresAt) {
        if (expiresAt != null && expiresAt.plus(UNKNOWN_AT_PLUGIN_GRACE).isAfter(Instant.now())) {
            return;
        }
        tx.executeWithoutResult(s -> repository.findByIdForUpdate(id)
                .filter(locked -> locked.getStatus() == TransactionStatus.PENDING)
                .ifPresent(locked -> {
                    log.warn("Plugin {} ne poznaje placanje za transakciju {} - zatvara se kao ERROR", code, id);
                    statusService.complete(locked, TransactionStatus.ERROR, "plugin " + code + " ne poznaje plaćanje");
                }));
    }
}
