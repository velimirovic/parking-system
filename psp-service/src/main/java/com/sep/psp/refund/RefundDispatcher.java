package com.sep.psp.refund;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.sep.psp.plugin.PaymentPluginClient;
import com.sep.psp.plugin.PaymentPluginClient.PluginUnavailableException;
import com.sep.psp.plugin.PluginDtos.RefundRequest;
import com.sep.psp.plugin.PluginDtos.RefundResponse;
import com.sep.psp.transaction.PspTransaction;
import com.sep.psp.transaction.PspTransactionRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Salje otvorene refundacije plugin-u kojim je transakcija placena. Kao i kod webhook-ova, zapis se
 * "zakupljuje" ({@code FOR UPDATE SKIP LOCKED} + next_attempt_at), pa vise instanci PSP-a ne salje istu
 * refundaciju istovremeno. Plugin je idempotentan po transakciji, pa ponovljeno slanje posle otkaza ne
 * vraca novac dvaput. Ponavlja se sa eksponencijalnim razmakom dok plugin ne vrati konacan odgovor.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RefundDispatcher {

    private static final int BATCH = 10;
    /** Duze od obrade cele serije (10 x najvise 10 s po pozivu plugin-a). */
    private static final int LEASE_SECONDS = 120;

    private final JdbcTemplate jdbc;
    private final RefundRepository repository;
    private final PspTransactionRepository transactionRepository;
    private final PaymentPluginClient pluginClient;
    private final RefundService service;

    @Scheduled(fixedDelay = 2_000, initialDelay = 10_000)
    public void dispatch() {
        List<UUID> leased = jdbc.queryForList("""
                update refund
                   set next_attempt_at = now() + make_interval(secs => ?)
                 where id in (select id from refund
                               where status = 'PENDING' and next_attempt_at <= now()
                               order by next_attempt_at
                               limit ?
                               for update skip locked)
                returning id
                """, UUID.class, LEASE_SECONDS, BATCH);
        for (UUID id : leased) {
            try {
                send(id);
            } catch (RuntimeException e) {
                log.error("Refundacija {} nije obradjena, pokusace se ponovo", id, e);
            }
        }
    }

    private void send(UUID refundId) {
        Refund refund = repository.findById(refundId).orElseThrow();
        PspTransaction t = transactionRepository.findById(refund.getTransactionId()).orElseThrow();
        RefundResponse response;
        try {
            response = pluginClient.refund(t.getPaymentMethod(), new RefundRequest(refund.getId(), t.getId(),
                    refund.getAmount(), refund.getCurrency(), refund.getReason()));
        } catch (PluginUnavailableException e) {
            response = null;
        }
        service.applyResult(refundId, response);
        log.info("Refundacija {} (transakcija {}, {}): {}", refundId, t.getId(), t.getPaymentMethod().getCode(),
                response == null ? "plugin nije dostupan" : response.status());
    }
}
