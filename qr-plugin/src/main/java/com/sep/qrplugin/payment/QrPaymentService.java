package com.sep.qrplugin.payment;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sep.qrplugin.common.PluginProperties;
import com.sep.qrplugin.payment.Dtos.BankCreateRequest;
import com.sep.qrplugin.payment.Dtos.BankCreateResponse;
import com.sep.qrplugin.payment.Dtos.BankRefundRequest;
import com.sep.qrplugin.payment.Dtos.BankRefundResponse;
import com.sep.qrplugin.payment.Dtos.BankStatus;
import com.sep.qrplugin.payment.Dtos.InitiateRequest;
import com.sep.qrplugin.payment.Dtos.InitiateResponse;
import com.sep.qrplugin.payment.Dtos.PaymentResult;
import com.sep.qrplugin.payment.Dtos.RefundRequest;
import com.sep.qrplugin.payment.Dtos.RefundResponse;
import com.sep.qrplugin.payment.ExternalClients.Response;

import lombok.extern.slf4j.Slf4j;

/**
 * Tok IPS QR plaćanja na strani PSP-a. Isti je kao kod kartice (zahtev banci po tabeli 2, STAN i PSP_TIMESTAMP
 * se upisuju pre poziva banke), osim što banka umesto forme za karticu prikazuje QR kod, a kupac plaća
 * mobilnom aplikacijom banke.
 *
 * <p>Mehanizam provere konačnog statusa (specifikacija: "PSP mora imati mehanizam kojim proverava konačan status
 * QR transakcije"): kupac plaća na telefonu, a ne na stranici koju PSP vidi, pa plugin ne čeka samo obaveštenje
 * banke. Dok je QR kod otvoren, plugin svakih {@code status-poll-seconds} proverava status kod banke
 * (MERCHANT_ID + STAN + PSP_TIMESTAMP); posle isteka koda proverava ređe, dok banka ne vrati konačan status.
 * Obaveštenje banke i provera statusa se obrađuju istim idempotentnim kodom, pa nije bitno šta stigne prvo.
 */
@Slf4j
@Service
public class QrPaymentService {

    private static final String BANK_NOTIFY_PATH = "/bank/notifications";
    private static final String METHOD = "QR";

    private final QrPaymentRepository repository;
    private final ExternalClients clients;
    private final PluginProperties properties;
    private final TransactionTemplate tx;

    public QrPaymentService(QrPaymentRepository repository, ExternalClients clients, PluginProperties properties,
                            PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.clients = clients;
        this.properties = properties;
        this.tx = new TransactionTemplate(transactionManager);
    }

    // ---------------------------------------------------------------- Core -> plugin

    public InitiateResponse initiate(InitiateRequest request) {
        String bankMerchantId = request.merchantConfig() == null ? null : request.merchantConfig().get("bankMerchantId");
        if (bankMerchantId == null || bankMerchantId.isBlank()) {
            return InitiateResponse.failed("Klijent nema podesen bankMerchantId za placanje QR kodom");
        }
        QrPayment payment = tx.execute(status -> repository.findByTransactionIdForUpdate(request.pspTransactionId())
                .orElseGet(() -> repository.saveAndFlush(newPayment(request, bankMerchantId))));
        if (payment.getBankPaymentUrl() != null) {
            // dupli klik / refresh na checkout-u: isti QR kod, banka ne otvara novi zahtev
            return payment.isFinal() ? InitiateResponse.failed("Placanje je vec zavrseno")
                    : InitiateResponse.pending(payment.getBankPaymentUrl());
        }

        Response<BankCreateResponse> response;
        try {
            response = clients.createBankPayment(new BankCreateRequest(payment.getBankMerchantId(), payment.getAmount(),
                    payment.getCurrency(), payment.getStan(), payment.getPspTimestamp(), payment.getReturnUrl(),
                    PluginProperties.trimSlash(properties.publicBaseUrl()) + BANK_NOTIFY_PATH, METHOD));
        } catch (Exception e) {
            log.warn("Banka nije dostupna za transakciju {}: {}", request.pspTransactionId(), e.toString());
            throw new BankUnavailableException();
        }
        if (response.status() >= 500) {
            log.warn("Banka je vratila HTTP {} za transakciju {}", response.status(), request.pspTransactionId());
            throw new BankUnavailableException();
        }
        if (response.body() == null || !METHOD.equals(response.body().method())
                || response.body().qrAmountRsd() == null) {
            log.warn("Banka je odbila QR zahtev za transakciju {}: HTTP {} {}", request.pspTransactionId(),
                    response.status(), response.raw());
            markError(payment.getTransactionId());
            return InitiateResponse.failed("Banka je odbila zahtev za placanje QR kodom");
        }
        BankCreateResponse created = response.body();
        tx.executeWithoutResult(status -> repository.findByTransactionIdForUpdate(payment.getTransactionId())
                .ifPresent(p -> {
                    p.setBankPaymentId(created.paymentId());
                    p.setBankPaymentUrl(created.paymentUrl());
                    p.setQrExpiresAt(created.expiresAt());
                    p.setAmountRsd(created.qrAmountRsd());
                    p.setExchangeRate(created.exchangeRate());
                    p.setStatus("PENDING");
                    p.setNextStatusCheckAt(Instant.now().plusSeconds(properties.statusPollSeconds()));
                }));
        log.info("Transakcija {}: banka je otvorila IPS QR placanje {} ({} {} = {} RSD, STAN {})",
                payment.getTransactionId(), created.paymentId(), payment.getAmount().toPlainString(),
                payment.getCurrency(), created.qrAmountRsd().toPlainString(), payment.getStan());
        return InitiateResponse.pending(created.paymentUrl());
    }

    // ---------------------------------------------------------------- banka -> plugin

    /** Obavestenje banke o rezultatu (korak 6). Idempotentno - ponovljeno obavestenje ne menja nista. */
    public void onBankStatus(BankStatus status) {
        UUID transactionId = tx.execute(s -> {
            QrPayment p = repository.findByBankPaymentIdForUpdate(status.paymentId())
                    .orElseThrow(() -> new UnknownPaymentException(status.paymentId()));
            // ponovljeno obavestenje o vec zavrsenom placanju se potvrdjuje, da ga banka ne bi slala dalje
            return apply(p, status) ? p.getTransactionId() : null;
        });
        if (transactionId != null) {
            forward(transactionId);
        }
    }

    /** @return true ako je status promenjen u konacan */
    private boolean apply(QrPayment p, BankStatus status) {
        if (p.isFinal() || "CREATED".equals(status.status())) {
            return false;
        }
        boolean matches = p.getStan().equals(status.stan())
                && p.getPspTimestamp().truncatedTo(ChronoUnit.MICROS).equals(status.pspTimestamp().truncatedTo(ChronoUnit.MICROS))
                && status.amount() != null && p.getAmount().compareTo(new BigDecimal(status.amount())) == 0
                && p.getCurrency().equals(status.currency());
        if (!matches) {
            // iznos, valuta ili STAN se ne poklapaju sa onim sto je PSP poslao - ne sme se tretirati kao uspeh
            log.error("Rezultat banke za {} se ne poklapa sa zahtevom (STAN/iznos/valuta)", status.paymentId());
            p.setStatus("ERROR");
        } else {
            p.setStatus(switch (status.status()) {
                case "APPROVED" -> "APPROVED";
                case "EXPIRED" -> "EXPIRED";
                default -> "DECLINED";
            });
        }
        p.setResponseCode(status.responseCode());
        p.setGlobalTransactionId(status.globalTransactionId());
        p.setAcquirerTimestamp(status.acquirerTimestamp());
        p.setNextCoreAttemptAt(Instant.now());
        p.setNextStatusCheckAt(null);
        return true;
    }

    // ---------------------------------------------------------------- plugin -> Core

    /**
     * Status placanja za PSP Core (GET /payments/{id}): Core ga trazi kada rezultat nije stigao na vreme
     * (npr. Core ili plugin nisu bili dostupni). Otvoreno placanje se javlja kao PENDING.
     */
    public Optional<PaymentResult> status(UUID transactionId) {
        return repository.findByTransactionId(transactionId).map(p -> new PaymentResult(p.getTransactionId(),
                p.isFinal() ? coreStatus(p) : "PENDING", p.getAmount(), p.getCurrency(), p.getStan(),
                p.getPspTimestamp(), p.getGlobalTransactionId(), p.getAcquirerTimestamp(), p.getResponseCode()));
    }

    private static String coreStatus(QrPayment p) {
        return switch (p.getStatus()) {
            case "APPROVED" -> "SUCCESS";
            case "EXPIRED" -> "EXPIRED";
            case "ERROR" -> "ERROR";
            default -> "FAILED";
        };
    }


    private void forward(UUID transactionId) {
        QrPayment p = repository.findByTransactionId(transactionId).orElse(null);
        if (p == null || !p.isFinal() || p.getCoreNotifiedAt() != null) {
            return;
        }
        String coreStatus = coreStatus(p);
        boolean ok = false;
        try {
            int code = clients.sendResult(new PaymentResult(p.getTransactionId(), coreStatus, p.getAmount(),
                    p.getCurrency(), p.getStan(), p.getPspTimestamp(), p.getGlobalTransactionId(),
                    p.getAcquirerTimestamp(), p.getResponseCode()));
            ok = code / 100 == 2;
            if (!ok) {
                log.warn("PSP Core je odbio rezultat za {} (HTTP {})", transactionId, code);
            }
        } catch (Exception e) {
            log.warn("PSP Core nije dostupan za rezultat {}: {}", transactionId, e.toString());
        }
        boolean delivered = ok;
        tx.executeWithoutResult(s -> repository.findByTransactionIdForUpdate(transactionId).ifPresent(locked -> {
            locked.setCoreAttempts(locked.getCoreAttempts() + 1);
            if (delivered) {
                locked.setCoreNotifiedAt(Instant.now());
                locked.setNextCoreAttemptAt(null);
            } else {
                locked.setNextCoreAttemptAt(Instant.now().plusSeconds(Math.min(600, 5L << Math.min(locked.getCoreAttempts(), 7))));
            }
        }));
    }

    // ---------------------------------------------------------------- povracaj

    /**
     * Povracaj odobrenog placanja. Kada banka jednom potvrdi povracaj, oznaka se cuva i ponovljen zahtev Core-a
     * vraca isti odgovor. Ako odgovor banke izostane, Core ponavlja zahtev, a banka prepoznaje isto placanje.
     */
    public RefundResponse refund(RefundRequest request) {
        QrPayment p = repository.findByTransactionId(request.pspTransactionId()).orElse(null);
        if (p == null) {
            return RefundResponse.rejected("Placanje ne postoji u plugin-u");
        }
        if (p.getRefundReference() != null) {
            return RefundResponse.completed(p.getRefundReference());
        }
        if (!"APPROVED".equals(p.getStatus())) {
            return RefundResponse.rejected("Placanje nije naplaceno");
        }
        if (request.amount() == null || p.getAmount().compareTo(request.amount()) != 0
                || !p.getCurrency().equals(request.currency())) {
            return RefundResponse.rejected("Iznos povracaja se ne poklapa sa placanjem");
        }

        Response<BankRefundResponse> response;
        try {
            response = clients.refundBankPayment(new BankRefundRequest(p.getBankMerchantId(), p.getStan(),
                    p.getPspTimestamp(), p.getAmount(), p.getCurrency()));
        } catch (Exception e) {
            log.warn("Banka nije dostupna za povracaj transakcije {}: {}", p.getTransactionId(), e.toString());
            throw new BankUnavailableException();
        }
        if (response.body() == null) {
            log.warn("Banka nije izvrsila povracaj transakcije {}: HTTP {} {}", p.getTransactionId(),
                    response.status(), response.raw());
            if (response.status() == 400 || response.status() == 404 || response.status() == 409) {
                return RefundResponse.rejected("Banka je odbila povracaj");
            }
            throw new BankUnavailableException();
        }
        BankRefundResponse refunded = response.body();
        tx.executeWithoutResult(s -> repository.findByTransactionIdForUpdate(p.getTransactionId()).ifPresent(locked -> {
            locked.setRefundReference(refunded.globalTransactionId());
            locked.setRefundedAt(refunded.refundedAt());
        }));
        log.info("Transakcija {}: banka je izvrsila povracaj {} ({} {})", p.getTransactionId(),
                refunded.globalTransactionId(), p.getAmount().toPlainString(), p.getCurrency());
        return RefundResponse.completed(refunded.globalTransactionId());
    }

    // ---------------------------------------------------------------- provera konacnog statusa

    @Scheduled(fixedDelay = 5_000, initialDelay = 10_000)
    public void retryForwarding() {
        repository.findUnforwarded(Instant.now(), PageRequest.of(0, 50)).forEach(this::forward);
    }

    /**
     * Aktivna provera statusa otvorenih QR placanja kod banke. Ako obavestenje banke kasni ili se izgubi,
     * konacan status svejedno stize do PSP-a (i dalje do parking sistema).
     */
    @Scheduled(fixedDelay = 3_000, initialDelay = 10_000)
    public void pollBankStatus() {
        List<UUID> due = repository.findDueForStatusCheck(Instant.now(), PageRequest.of(0, 50));
        for (UUID transactionId : due) {
            Optional<QrPayment> found = repository.findByTransactionId(transactionId);
            if (found.isEmpty()) {
                continue;
            }
            QrPayment p = found.get();
            try {
                Response<BankStatus> response = clients.bankStatus(p.getBankMerchantId(), p.getStan(), p.getPspTimestamp());
                if (response.body() != null && !"CREATED".equals(response.body().status())) {
                    UUID changed = tx.execute(s -> repository.findByTransactionIdForUpdate(transactionId)
                            .map(locked -> apply(locked, response.body()) ? locked.getTransactionId() : null).orElse(null));
                    if (changed != null) {
                        log.info("Status QR transakcije {} preuzet proverom kod banke: {}", transactionId,
                                response.body().status());
                        forward(changed);
                    }
                    continue;
                }
            } catch (Exception e) {
                log.warn("Provera statusa kod banke za {} nije uspela: {}", transactionId, e.toString());
            }
            tx.executeWithoutResult(s -> repository.findByTransactionIdForUpdate(transactionId)
                    .filter(locked -> "PENDING".equals(locked.getStatus()))
                    .ifPresent(locked -> {
                        locked.setStatusChecks(locked.getStatusChecks() + 1);
                        locked.setNextStatusCheckAt(Instant.now().plusSeconds(nextPollDelay(locked)));
                    }));
        }
    }

    /** Dok QR kod vazi - cesto (kupac upravo placa); posle isteka - redje, dok banka ne zatvori zahtev. */
    private long nextPollDelay(QrPayment p) {
        boolean open = p.getQrExpiresAt() == null || Instant.now().isBefore(p.getQrExpiresAt());
        return open ? properties.statusPollSeconds() : properties.statusPollAfterExpirySeconds();
    }

    // ----------------------------------------------------------------

    private QrPayment newPayment(InitiateRequest request, String bankMerchantId) {
        QrPayment p = new QrPayment();
        p.setTransactionId(request.pspTransactionId());
        p.setMerchantId(request.merchantId());
        p.setBankMerchantId(bankMerchantId);
        p.setStan(String.format("%06d", repository.nextStan()));
        p.setPspTimestamp(Instant.now().truncatedTo(ChronoUnit.MICROS));
        p.setAmount(request.amount());
        p.setCurrency(request.currency());
        p.setReturnUrl(request.returnUrl());
        p.setStatus("INITIATING");
        return p;
    }

    private void markError(UUID transactionId) {
        tx.executeWithoutResult(s -> repository.findByTransactionIdForUpdate(transactionId).ifPresent(p -> {
            if ("INITIATING".equals(p.getStatus())) {
                // Core ostaje u INIT (kupac bira drugu metodu), pa se ovaj ishod ne prosledjuje Core-u
                p.setStatus("ERROR");
                p.setCoreNotifiedAt(Instant.now());
            }
        }));
    }

    public static class BankUnavailableException extends RuntimeException {
    }

    public static class UnknownPaymentException extends RuntimeException {
        public UnknownPaymentException(String paymentId) {
            super("Nepoznat PAYMENT_ID " + paymentId);
        }
    }
}
