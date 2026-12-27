package com.sep.cryptoplugin.payment;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sep.cryptoplugin.common.PluginProperties;
import com.sep.cryptoplugin.payment.BitcoinApi.ChainOutput;

import lombok.extern.slf4j.Slf4j;

/**
 * Pracenje uplata na testnoj mrezi. Mreza ne salje obavestenja, pa plugin sam proverava adrese otvorenih placanja.
 *
 * <p>Pravila:
 * <ul>
 *   <li>placanje uspeva samo ako je tacan iznos vidjen na mrezi do isteka kursa i dobio potreban broj potvrda.
 *       Odlucuje trenutak kada je uplata prvi put vidjena, a ne kada je potvrdjena: na blok kupac ne moze da utice;</li>
 *   <li>pogresan iznos zatvara placanje kao DECLINED; bez uplate u roku placanje je EXPIRED;</li>
 *   <li>svaka druga uplata (pogresan iznos, posle roka, druga uplata za isti nalog) ceka povracaj posiljaocu;</li>
 *   <li>zavrsena placanja se prate jos {@link #WATCH_FINAL}, jer kupac moze da uplati i posle roka.</li>
 * </ul>
 * Redovi se zakupljuju ({@code FOR UPDATE SKIP LOCKED}), pa vise instanci plugin-a ne proverava isto placanje.
 */
@Slf4j
@Component
public class DepositMonitor {

    private static final int BATCH = 50;
    private static final Duration WATCH_FINAL = Duration.ofHours(24);
    private static final Duration FINAL_POLL = Duration.ofMinutes(5);

    private final JdbcTemplate jdbc;
    private final CryptoPaymentRepository payments;
    private final CryptoDepositRepository deposits;
    private final BitcoinApi api;
    private final PluginProperties properties;
    private final TransactionTemplate tx;

    public DepositMonitor(JdbcTemplate jdbc, CryptoPaymentRepository payments, CryptoDepositRepository deposits,
                          BitcoinApi api, PluginProperties properties, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.deposits = deposits;
        this.api = api;
        this.properties = properties;
        this.tx = new TransactionTemplate(transactionManager);
    }

    @Scheduled(fixedDelay = 2_000, initialDelay = 5_000)
    public void run() {
        List<UUID> due = jdbc.queryForList("""
                update crypto_plugin.crypto_payment
                   set next_check_at = now() + make_interval(secs => ?)
                 where transaction_id in (select transaction_id from crypto_plugin.crypto_payment
                                           where next_check_at <= now()
                                           order by next_check_at
                                           limit ?
                                           for update skip locked)
                returning transaction_id
                """, UUID.class, properties.pollSeconds(), BATCH);
        if (due.isEmpty()) {
            return;
        }
        try {
            int tip = api.tipHeight();
            for (UUID id : due) {
                check(id, tip);
            }
        } catch (ExternalServiceException e) {
            // nedostupna mreza ne menja nijedno placanje; ista placanja dolaze na red posle poll-seconds
            log.warn("Provera uplata je odlozena: {}", e.getMessage());
        }
    }

    private void check(UUID transactionId, int tip) {
        String address = payments.findById(transactionId).orElseThrow().getAddress();
        List<ChainOutput> outputs = api.outputsTo(address);
        Set<String> known = new HashSet<>();
        deposits.findByTransactionIdOrderByFirstSeenAtAscVoutAsc(transactionId).forEach(d -> known.add(key(d)));
        Map<String, Instant> firstSeen = new HashMap<>();
        for (ChainOutput o : outputs) {
            if (!known.contains(key(o))) {
                firstSeen.put(key(o), firstSeen(o));
            }
        }
        tx.executeWithoutResult(s -> {
            CryptoPayment payment = payments.findForUpdate(transactionId).orElseThrow();
            List<CryptoDeposit> all = sync(transactionId, outputs, firstSeen, tip);
            evaluate(payment, all, properties.requiredConfirmations(), Instant.now());
        });
    }

    /** Ako je plugin bio ugasen, vreme uplate se uzima iz mempool-a ili bloka, da kupac ne bi snosio nas zastoj. */
    private Instant firstSeen(ChainOutput output) {
        Instant now = Instant.now();
        Instant onChain = output.blockTime() != null ? output.blockTime() : api.mempoolTime(output.txid());
        return onChain == null || onChain.isAfter(now) ? now : onChain;
    }

    private List<CryptoDeposit> sync(UUID transactionId, List<ChainOutput> outputs, Map<String, Instant> firstSeen,
                                     int tip) {
        Map<String, CryptoDeposit> stored = new HashMap<>();
        deposits.findByTransactionIdOrderByFirstSeenAtAscVoutAsc(transactionId).forEach(d -> stored.put(key(d), d));
        for (ChainOutput o : outputs) {
            CryptoDeposit d = stored.get(key(o));
            if (d == null) {
                d = new CryptoDeposit();
                d.setTransactionId(transactionId);
                d.setTxid(o.txid());
                d.setVout(o.vout());
                d.setAmountSats(o.sats());
                d.setSenderAddress(o.sender());
                d.setFirstSeenAt(firstSeen.getOrDefault(key(o), Instant.now()));
                d.setStatus("SEEN");
                stored.put(key(o), d);
                log.info("Transakcija {}: vidjena uplata {} ({} sat)", transactionId, o.txid(), o.sats());
            }
            d.setConfirmations(o.blockHeight() == null ? 0 : Math.max(1, tip - o.blockHeight() + 1));
            deposits.save(d);
        }
        // nepotvrdjena uplata moze da nestane sa mreze (kupac ju je zamenio drugom transakcijom)
        Set<String> onChain = new HashSet<>();
        outputs.forEach(o -> onChain.add(key(o)));
        stored.values().removeIf(d -> {
            boolean gone = d.seen() && !onChain.contains(key(d));
            if (gone) {
                deposits.delete(d);
            }
            return gone;
        });
        return new ArrayList<>(stored.values());
    }

    /** Odluka o placanju i svakoj uplati; menja samo prosledjene objekte. */
    static void evaluate(CryptoPayment p, List<CryptoDeposit> all, int required, Instant now) {
        List<CryptoDeposit> open = all.stream().filter(CryptoDeposit::seen)
                .sorted(Comparator.comparing(CryptoDeposit::getFirstSeenAt)
                        .thenComparing(CryptoDeposit::getVout))
                .toList();
        for (CryptoDeposit d : open) {
            if (!p.isFinal() && confirmed(d, required) && inTime(d, p) && d.getAmountSats() == p.getAmountSats()) {
                d.setStatus("ACCEPTED");
                p.setGlobalTransactionId(d.getTxid());
                p.setAcquirerTimestamp(d.getFirstSeenAt());
                close(p, "APPROVED", null, now);
            }
        }
        boolean rightAmountOnTheWay = open.stream().anyMatch(d -> d.seen() && !confirmed(d, required) && inTime(d, p)
                && d.getAmountSats() == p.getAmountSats());
        for (CryptoDeposit d : open) {
            if (d.seen() && confirmed(d, required)) {
                d.setStatus("RETURN_DUE");
                if (!p.isFinal() && inTime(d, p) && !rightAmountOnTheWay) {
                    close(p, "DECLINED", "WRONG_AMOUNT", now);
                }
            }
        }
        boolean waitingForBlock = open.stream().anyMatch(d -> d.seen() && inTime(d, p));
        if (!p.isFinal() && now.isAfter(p.getRateLockedUntil()) && !waitingForBlock) {
            close(p, "EXPIRED", null, now);
        }
        if (p.isFinal()) {
            boolean stillWatched = now.isBefore(p.getCreatedAt().plus(WATCH_FINAL))
                    || open.stream().anyMatch(CryptoDeposit::seen);
            p.setNextCheckAt(stillWatched ? now.plus(FINAL_POLL) : null);
        }
    }

    private static void close(CryptoPayment p, String status, String responseCode, Instant now) {
        p.setStatus(status);
        p.setResponseCode(responseCode);
        p.setNextCoreAttemptAt(now);
        log.info("Transakcija {}: kripto placanje {}", p.getTransactionId(), status);
    }

    private static boolean confirmed(CryptoDeposit d, int required) {
        return d.getConfirmations() >= required;
    }

    private static boolean inTime(CryptoDeposit d, CryptoPayment p) {
        return !d.getFirstSeenAt().isAfter(p.getRateLockedUntil());
    }

    private static String key(CryptoDeposit d) {
        return d.getTxid() + ":" + d.getVout();
    }

    private static String key(ChainOutput o) {
        return o.txid() + ":" + o.vout();
    }
}
