package com.sep.cryptoplugin.payment;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.sep.cryptoplugin.payment.CryptoWallet.SignedReturn;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Vracanje uplata posiljaocu: refundacija koju trazi PSP Core i uplate koje nisu prihvacene (pogresan iznos, posle
 * roka, dvostruka uplata). Naknada mreze se odbija od iznosa.
 *
 * <p>RETURN_DUE -> potpisana i sacuvana transakcija (RETURNING) -> slanje, ponavlja se dok je mreza ne potvrdi
 * (RETURNED). RETURN_FAILED zahteva rucnu obradu.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DepositReturner {

    private final JdbcTemplate jdbc;
    private final CryptoDepositRepository deposits;
    private final CryptoPaymentRepository payments;
    private final CryptoWallet wallet;
    private final BitcoinApi api;

    @Scheduled(fixedDelay = 5_000, initialDelay = 5_000)
    public void run() {
        List<UUID> due = jdbc.queryForList("""
                update crypto_plugin.crypto_deposit
                   set next_return_at = now() + interval '30 seconds'
                 where id in (select id from crypto_plugin.crypto_deposit
                               where status in ('RETURN_DUE', 'RETURNING') and next_return_at <= now()
                               order by next_return_at
                               limit 20
                               for update skip locked)
                returning id
                """, UUID.class);
        for (UUID id : due) {
            try {
                process(deposits.findById(id).orElseThrow());
            } catch (RuntimeException e) {
                log.warn("Povracaj uplate {} je odlozen: {}", id, e.toString());
            }
        }
    }

    private void process(CryptoDeposit d) {
        String txid = d.getReturnTxid();
        String raw = d.getReturnRawTx();
        if ("RETURN_DUE".equals(d.getStatus())) {
            CryptoPayment p = payments.findById(d.getTransactionId()).orElseThrow();
            SignedReturn signed = d.getSenderAddress() == null ? null
                    : wallet.signReturn(p.getMerchantId(), p.getKeyIndex(), d, api.feeRate());
            if (signed == null) {
                log.error("Uplata {} ({} sat) ne moze da se vrati - potrebna rucna obrada", d.getTxid(), d.getAmountSats());
                jdbc.update("update crypto_plugin.crypto_deposit set status = 'RETURN_FAILED' where id = ?", d.getId());
                return;
            }
            // uslov na status: ako je druga instanca vec potpisala povracaj, salje se njena transakcija
            int saved = jdbc.update("""
                    update crypto_plugin.crypto_deposit
                       set status = 'RETURNING', return_txid = ?, return_raw_tx = ?
                     where id = ? and status = 'RETURN_DUE'
                    """, signed.txid(), signed.rawTx(), d.getId());
            if (saved == 0) {
                return;
            }
            txid = signed.txid();
            raw = signed.rawTx();
        }
        Boolean confirmed = api.confirmed(txid);
        if (confirmed == null) {
            api.broadcast(raw);
            log.info("Uplata {} se vraca na {} transakcijom {}", d.getTxid(), d.getSenderAddress(), txid);
        } else if (confirmed) {
            jdbc.update("update crypto_plugin.crypto_deposit set status = 'RETURNED', returned_at = now() where id = ?",
                    d.getId());
            log.info("Povracaj uplate {} je potvrdjen na mrezi ({})", d.getTxid(), txid);
        }
    }
}
