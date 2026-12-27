package com.sep.cryptoplugin.payment;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.sep.cryptoplugin.common.ApiException;
import com.sep.cryptoplugin.common.PluginProperties;
import com.sep.cryptoplugin.payment.Dtos.DepositView;
import com.sep.cryptoplugin.payment.Dtos.InitiateRequest;
import com.sep.cryptoplugin.payment.Dtos.InitiateResponse;
import com.sep.cryptoplugin.payment.Dtos.PaymentResult;
import com.sep.cryptoplugin.payment.Dtos.PaymentView;
import com.sep.cryptoplugin.payment.Dtos.RefundRequest;
import com.sep.cryptoplugin.payment.Dtos.RefundResponse;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Otvaranje kripto placanja, status za PSP Core i prikaz kupcu. */
@Slf4j
@Service
@RequiredArgsConstructor
public class CryptoPaymentService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final CryptoPaymentRepository repository;
    private final CryptoDepositRepository deposits;
    private final ExchangeRates rates;
    private final CryptoWallet wallet;
    private final PluginProperties properties;

    /** Idempotentno: dupli klik ili refresh na checkout-u vraca istu adresu i isti zakljucan kurs. */
    public InitiateResponse initiate(InitiateRequest request) {
        CryptoPayment existing = repository.findById(request.pspTransactionId()).orElse(null);
        if (existing != null) {
            return existing.isFinal() ? InitiateResponse.failed("Placanje je vec zavrseno")
                    : InitiateResponse.pending(pageUrl(existing.getTransactionId()));
        }
        BigDecimal price = rates.btcPrice(request.currency());
        if (price == null) {
            return InitiateResponse.failed("Valuta " + request.currency() + " nije podrzana za kripto placanje");
        }
        long sats = ExchangeRates.toSats(request.amount(), price);
        if (sats < properties.minAmountSats()) {
            return InitiateResponse.failed("Iznos je premali za placanje kriptovalutom");
        }

        Instant lock = Instant.now().plus(Duration.ofMinutes(properties.rateLockMinutes()));
        CryptoPayment p = new CryptoPayment();
        p.setTransactionId(request.pspTransactionId());
        p.setMerchantId(request.merchantId());
        p.setAmount(request.amount());
        p.setCurrency(request.currency());
        p.setExchangeRate(price);
        p.setAmountSats(sats);
        // nasumican indeks: ni posle brisanja baze ne moze ponovo da se izda adresa sa starim uplatama
        p.setKeyIndex(RANDOM.nextInt(Integer.MAX_VALUE));
        p.setAddress(wallet.address(request.merchantId(), p.getKeyIndex()));
        p.setRateLockedUntil(request.expiresAt().isBefore(lock) ? request.expiresAt() : lock);
        p.setStatus("PENDING");
        p.setNextCheckAt(Instant.now());
        repository.save(p);
        log.info("Transakcija {}: otvoreno kripto placanje {} {} = {} sat na {}", p.getTransactionId(),
                p.getAmount().toPlainString(), p.getCurrency(), sats, p.getAddress());
        return InitiateResponse.pending(pageUrl(p.getTransactionId()));
    }

    public PaymentView view(UUID transactionId) {
        CryptoPayment p = repository.findById(transactionId)
                .orElseThrow(() -> ApiException.notFound("Plaćanje ne postoji"));
        String btc = ExchangeRates.toBtc(p.getAmountSats()).toPlainString();
        return new PaymentView(properties.network(), p.getAddress(), btc,
                QrCode.svgDataUrl("bitcoin:" + p.getAddress() + "?amount=" + btc),
                p.getAmount(), p.getCurrency(), p.getExchangeRate(), p.getRateLockedUntil(), Instant.now(),
                properties.requiredConfirmations(), p.getStatus(),
                deposits.findByTransactionIdOrderByFirstSeenAtAscVoutAsc(transactionId).stream()
                        .map(d -> new DepositView(d.getTxid(), ExchangeRates.toBtc(d.getAmountSats()).toPlainString(),
                                d.getConfirmations(), d.getStatus(), d.getReturnTxid()))
                        .toList());
    }

    /** Status za PSP Core (GET /payments/{id}) kada rezultat nije stigao na vreme. */
    public Optional<PaymentResult> status(UUID transactionId) {
        return repository.findById(transactionId).map(CryptoPaymentService::result);
    }

    static PaymentResult result(CryptoPayment p) {
        String status = switch (p.getStatus()) {
            case "APPROVED" -> "SUCCESS";
            case "DECLINED" -> "FAILED";
            default -> p.getStatus(); // PENDING, EXPIRED
        };
        return new PaymentResult(p.getTransactionId(), status, p.getAmount(), p.getCurrency(),
                p.getGlobalTransactionId(), p.getAcquirerTimestamp(), p.getResponseCode());
    }

    /**
     * Refundacija placenog naloga. Ovde se povracaj samo zakaze; {@link DepositReturner} ga izvrsava, a Core
     * ponavlja zahtev dok ne dobije COMPLETED.
     */
    @Transactional
    public RefundResponse refund(RefundRequest request) {
        // lock: dva paralelna zahteva zakazuju jedan povracaj
        CryptoPayment p = repository.findForUpdate(request.pspTransactionId()).orElse(null);
        if (p == null) {
            return RefundResponse.rejected("Placanje ne postoji u plugin-u");
        }
        if (!"APPROVED".equals(p.getStatus())) {
            return RefundResponse.rejected("Placanje nije naplaceno");
        }
        if (request.amount() == null || p.getAmount().compareTo(request.amount()) != 0
                || !p.getCurrency().equals(request.currency())) {
            return RefundResponse.rejected("Iznos povracaja se ne poklapa sa placanjem");
        }
        CryptoDeposit d = deposits.findByTransactionIdOrderByFirstSeenAtAscVoutAsc(p.getTransactionId()).stream()
                .filter(x -> x.getTxid().equals(p.getGlobalTransactionId()) && x.getAmountSats() == p.getAmountSats())
                .findFirst().orElseThrow();
        return switch (d.getStatus()) {
            case "RETURNED" -> new RefundResponse("COMPLETED", d.getReturnTxid(), null);
            case "RETURN_FAILED" -> RefundResponse.rejected("Uplata ne moze da se vrati na adresu posiljaoca");
            case "ACCEPTED" -> {
                d.setStatus("RETURN_DUE");
                d.setNextReturnAt(Instant.now());
                yield new RefundResponse("PENDING", null, null);
            }
            default -> new RefundResponse("PENDING", d.getReturnTxid(), null);
        };
    }

    private String pageUrl(UUID transactionId) {
        return PluginProperties.trimSlash(properties.checkoutBaseUrl()) + "/placanje/" + transactionId + "/kripto";
    }
}
