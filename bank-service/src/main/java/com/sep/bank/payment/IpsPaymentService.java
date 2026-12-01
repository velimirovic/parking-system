package com.sep.bank.payment;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sep.bank.account.Account;
import com.sep.bank.account.AccountRepository;
import com.sep.bank.account.CurrencyConverter;
import com.sep.bank.account.CurrencyConverter.Conversion;
import com.sep.bank.common.exception.ApiException;
import com.sep.bank.ips.IpsQrCode;
import com.sep.bank.ips.IpsQrCode.Parsed;
import com.sep.bank.ips.Mod97;
import com.sep.bank.ips.QrImageGenerator;
import com.sep.bank.mobile.MobileDtos.IpsPreview;
import com.sep.bank.mobile.MobileDtos.IpsResult;
import com.sep.bank.payment.PaymentDtos.IpsView;
import com.sep.bank.paymentrequest.AcquirerMerchantRepository;
import com.sep.bank.paymentrequest.PaymentRequest;
import com.sep.bank.paymentrequest.PaymentRequestRepository;
import com.sep.bank.paymentrequest.PaymentRequestStatus;
import com.sep.bank.paymentrequest.PspNotifier;
import com.sep.bank.transaction.BankTransaction;
import com.sep.bank.transaction.BankTransactionRepository;
import com.sep.bank.transaction.GlobalTransactionIds;

import lombok.extern.slf4j.Slf4j;

/**
 * Plaćanje IPS QR kodom - korak 4 kada kupac izabere QR umesto kartice. Ostatak toka (zahtev PSP-a, rezervacija
 * sredstava, obaveštenje PSP-u) je isti kao kod kartice.
 *
 * <ol>
 *   <li>Stranica banke prikazuje QR kod sa iznosom u dinarima (kurs zaključan pri kreiranju zahteva).</li>
 *   <li>Kupac skenira kod mobilnom aplikacijom; banka proverava kod po NBS standardu i po pozivu na broj (RO)
 *       pronalazi zahtev. Račun (R) i iznos (I) iz koda moraju biti isti kao u zahtevu - izmenjen kod se odbija
 *       i ne troši pokušaj (specijalni slučaj 1).</li>
 *   <li>Plaća se sa računa prijavljenog korisnika. Jedan QR kod = jedan pokušaj (atomski UPDATE, specijalni
 *       slučaj 4), a sredstva se rezervišu uslovnim UPDATE-om, pa paralelna plaćanja sa istog računa ne mogu da
 *       odu u minus (specijalni slučaj 8).</li>
 * </ol>
 */
@Slf4j
@Service
public class IpsPaymentService {

    private final PaymentRequestRepository requestRepository;
    private final AcquirerMerchantRepository merchantRepository;
    private final AccountRepository accountRepository;
    private final BankTransactionRepository transactionRepository;
    private final CurrencyConverter converter;
    private final QrImageGenerator qrImages;
    private final PspNotifier notifier;
    private final TransactionTemplate tx;

    public IpsPaymentService(PaymentRequestRepository requestRepository,
                             AcquirerMerchantRepository merchantRepository,
                             AccountRepository accountRepository,
                             BankTransactionRepository transactionRepository,
                             CurrencyConverter converter,
                             QrImageGenerator qrImages,
                             PspNotifier notifier,
                             PlatformTransactionManager transactionManager) {
        this.requestRepository = requestRepository;
        this.merchantRepository = merchantRepository;
        this.accountRepository = accountRepository;
        this.transactionRepository = transactionRepository;
        this.converter = converter;
        this.qrImages = qrImages;
        this.notifier = notifier;
        this.tx = new TransactionTemplate(transactionManager);
    }

    // ------------------------------------------------------------------ stranica banke sa QR kodom

    public IpsView view(String paymentId) {
        PaymentRequest r = requestRepository.findByPaymentId(paymentId).filter(PaymentRequest::isQr)
                .orElseThrow(() -> ApiException.notFound("Plaćanje ne postoji"));
        String status = effectiveStatus(r);
        boolean open = PaymentRequestStatus.CREATED.name().equals(status) && !r.isAttemptUsed();
        Parsed qr = IpsQrCode.parse(r.getQrPayload());
        return new IpsView(r.getPaymentId(), merchantName(r), Mod97.formatAccount(qr.account()), r.getAmount(),
                r.getCurrency(), r.getQrAmountRsd(), r.getQrExchangeRate(), qr.get("S"), qr.get("SF"), qr.get("RO"),
                open ? r.getQrPayload() : null, open ? qrImages.svgDataUrl(r.getQrPayload()) : null, status,
                r.getResponseCode(), r.getExpiresAt(), Instant.now(), open ? null : r.getResultUrl());
    }

    // ------------------------------------------------------------------ mobilna aplikacija

    /** Pregled pre potvrde: proverava kod i da li je plaćanje još otvoreno, ništa ne menja. */
    public IpsPreview preview(String payload) {
        Resolved resolved = resolve(payload);
        PaymentRequest r = resolved.request();
        ensureOpen(r);
        return new IpsPreview(resolved.qr().get("N"), Mod97.formatAccount(resolved.qr().account()),
                r.getQrAmountRsd(), resolved.qr().get("SF"), resolved.qr().get("S"), resolved.qr().get("RO"),
                r.getAmount(), r.getCurrency(), r.getQrExchangeRate(), r.getExpiresAt(), Instant.now());
    }

    public IpsResult pay(UUID customerId, String payload, String accountNumber) {
        Resolved resolved = resolve(payload);
        Account payer = payerAccount(customerId, accountNumber);
        if (payer.getId().equals(resolved.request().getMerchantAccountId())) {
            throw ApiException.badRequest("SAME_ACCOUNT", "Račun platioca i primaoca ne može biti isti.");
        }
        String paymentId = resolved.request().getPaymentId();
        IpsResult result = tx.execute(status -> execute(claim(paymentId), payer, resolved.qr()));
        notifier.notifyAsync(paymentId);
        return result;
    }

    // ------------------------------------------------------------------

    private Resolved resolve(String payload) {
        Parsed qr = IpsQrCode.parse(payload);
        if (!qr.valid()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_QR",
                    "QR kod nije ispravan IPS QR kod.", Map.of("errors", qr.errors()));
        }
        String ro = qr.get("RO");
        PaymentRequest r = ro == null ? null
                : requestRepository.findByQrReference(ro).filter(PaymentRequest::isQr).orElse(null);
        if (r == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "QR_NOT_FOUND",
                    "Ovaj QR kod nije nalog za plaćanje kod SEP banke.");
        }
        Account payee = accountRepository.findById(r.getMerchantAccountId()).orElseThrow();
        boolean sameAccount = Mod97.normalizeAccount(payee.getAccountNumber()).equals(qr.account());
        boolean sameAmount = r.getQrAmountRsd().compareTo(qr.amountRsd()) == 0;
        if (!sameAccount || !sameAmount) {
            // iznos ili račun su izmenjeni posle generisanja koda - ne sme se platiti ni potrošiti pokušaj
            log.error("IPS QR za {} se ne poklapa sa zahtevom (racun: {}, iznos: {})", r.getPaymentId(),
                    sameAccount ? "isti" : "IZMENJEN", sameAmount ? "isti" : "IZMENJEN");
            throw new ApiException(HttpStatus.CONFLICT, "QR_MISMATCH",
                    "Račun ili iznos u QR kodu ne odgovaraju nalogu prodavca. Plaćanje nije izvršeno.");
        }
        return new Resolved(qr, r);
    }

    private void ensureOpen(PaymentRequest r) {
        String status = effectiveStatus(r);
        if (PaymentRequestStatus.EXPIRED.name().equals(status)) {
            throw new ApiException(HttpStatus.GONE, "PAYMENT_EXPIRED", "QR kod je istekao. Pokrenite plaćanje ponovo.");
        }
        if (!PaymentRequestStatus.CREATED.name().equals(status) || r.isAttemptUsed()) {
            throw new ApiException(HttpStatus.CONFLICT, "ATTEMPT_USED", "Ovaj QR kod je već iskorišćen.");
        }
    }

    /** Zauzima jedini pokušaj plaćanja (isti atomski UPDATE kao forma za karticu). */
    private PaymentRequest claim(String paymentId) {
        if (requestRepository.claimAttempt(paymentId, Instant.now()) == 1) {
            return requestRepository.findByPaymentId(paymentId).orElseThrow();
        }
        ensureOpen(requestRepository.findByPaymentId(paymentId).orElseThrow());
        // claimAttempt nije uspeo, a zahtev deluje otvoren - istekao je u medjuvremenu
        throw new ApiException(HttpStatus.GONE, "PAYMENT_EXPIRED", "QR kod je istekao. Pokrenite plaćanje ponovo.");
    }

    private IpsResult execute(PaymentRequest request, Account payer, Parsed qr) {
        Conversion debit = converter.convert(request.getQrAmountRsd(), "RSD", payer.getCurrency());
        String code = accountRepository.reserve(payer.getId(), debit.amount()) == 1
                ? CardPaymentService.APPROVED : CardPaymentService.INSUFFICIENT_FUNDS;
        boolean approved = CardPaymentService.APPROVED.equals(code);

        BankTransaction t = new BankTransaction();
        t.setPaymentRequestId(request.getId());
        t.setPayerAccountId(payer.getId());
        t.setPayeeAccountId(request.getMerchantAccountId());
        t.setGlobalTransactionId(GlobalTransactionIds.next());
        t.setAmount(request.getAmount());
        t.setCurrency(request.getCurrency());
        t.setDebitAmount(debit.amount());
        t.setDebitCurrency(payer.getCurrency());
        t.setExchangeRate(request.getQrExchangeRate());
        t.setType("QR");
        t.setStatus(approved ? "RESERVED" : "DECLINED");
        t.setResponseCode(code);
        t.setAcquirerTimestamp(Instant.now());
        transactionRepository.save(t);

        // posle claimAttempt/reserve (clearAutomatically) zahtev se ponovo ucitava
        PaymentRequest fresh = requestRepository.findByPaymentId(request.getPaymentId()).orElseThrow();
        fresh.setStatus(approved ? PaymentRequestStatus.COMPLETED : PaymentRequestStatus.FAILED);
        fresh.setResponseCode(code);
        fresh.setCompletedAt(Instant.now());
        fresh.setNextNotifyAt(Instant.now());
        requestRepository.save(fresh);
        log.info("IPS placanje {}: {} (kod {}, {} RSD, racun platioca *{})", request.getPaymentId(),
                approved ? "odobreno" : "odbijeno", code, request.getQrAmountRsd().toPlainString(),
                last4(payer.getAccountNumber()));
        return new IpsResult(approved ? "APPROVED" : "DECLINED", code,
                approved ? "Plaćanje je izvršeno." : "Plaćanje je odbijeno: nema dovoljno sredstava na računu.",
                t.getGlobalTransactionId(), request.getQrAmountRsd(), qr.get("N"), payer.getAccountNumber());
    }

    /** Plaća se isključivo sa računa prijavljenog korisnika. */
    private Account payerAccount(UUID customerId, String accountNumber) {
        List<Account> accounts = accountRepository.findByCustomerIdOrderByCreatedAt(customerId);
        if (accounts.isEmpty()) {
            throw ApiException.badRequest("NO_ACCOUNT", "Nemate račun sa kog možete platiti.");
        }
        if (accountNumber == null || accountNumber.isBlank()) {
            return accounts.get(0);
        }
        return accounts.stream().filter(a -> a.getAccountNumber().equals(accountNumber.trim())).findFirst()
                .orElseThrow(() -> ApiException.badRequest("UNKNOWN_ACCOUNT", "Izabrani račun ne pripada vama."));
    }

    private String merchantName(PaymentRequest r) {
        return merchantRepository.findByMerchantCode(r.getMerchantCode()).map(m -> m.getName()).orElse(r.getMerchantCode());
    }

    private static String effectiveStatus(PaymentRequest r) {
        boolean expired = r.getStatus() == PaymentRequestStatus.CREATED && !Instant.now().isBefore(r.getExpiresAt());
        return expired ? PaymentRequestStatus.EXPIRED.name() : r.getStatus().name();
    }

    private static String last4(String account) {
        return account.length() <= 4 ? account : account.substring(account.length() - 4);
    }

    private record Resolved(Parsed qr, PaymentRequest request) {
    }
}
