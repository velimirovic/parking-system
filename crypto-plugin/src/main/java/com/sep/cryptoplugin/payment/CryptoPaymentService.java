package com.sep.cryptoplugin.payment;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.sep.cryptoplugin.common.ApiException;
import com.sep.cryptoplugin.common.PluginProperties;
import com.sep.cryptoplugin.payment.Dtos.InitiateRequest;
import com.sep.cryptoplugin.payment.Dtos.InitiateResponse;
import com.sep.cryptoplugin.payment.Dtos.PaymentView;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Otvaranje kripto placanja i prikaz kupcu. */
@Slf4j
@Service
@RequiredArgsConstructor
public class CryptoPaymentService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final CryptoPaymentRepository repository;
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
                properties.requiredConfirmations(), p.getStatus());
    }

    private String pageUrl(UUID transactionId) {
        return PluginProperties.trimSlash(properties.checkoutBaseUrl()) + "/placanje/" + transactionId + "/kripto";
    }
}
