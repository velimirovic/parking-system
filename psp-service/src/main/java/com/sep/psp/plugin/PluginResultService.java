package com.sep.psp.plugin;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.sep.psp.common.exception.ApiException;
import com.sep.psp.plugin.PluginDtos.PluginResult;
import com.sep.psp.transaction.PspTransaction;
import com.sep.psp.transaction.PspTransactionRepository;
import com.sep.psp.transaction.TransactionStatus;
import com.sep.psp.transaction.TransactionStatusService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Primena rezultata plugin-a na PSP transakciju. Isti kod koriste obavestenje plugin-a (push) i provera statusa
 * kod plugin-a (pull, {@link PendingTransactionChecker}), pa je svejedno sta stigne prvo: prvi konacan status
 * pobedjuje, a ponovljen rezultat se ignorise.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PluginResultService {

    private final PspTransactionRepository repository;
    private final TransactionStatusService statusService;

    /**
     * @param source "obaveštenje plugin-a" ili "provera statusa" (za trag)
     * @return true ako je transakcija ovim rezultatom prešla u konačan status
     */
    @Transactional
    public boolean apply(String code, PluginResult result, String source) {
        PspTransaction t = repository.findByIdForUpdate(result.pspTransactionId())
                .orElseThrow(() -> ApiException.notFound("Transakcija ne postoji"));
        if (t.getPaymentMethod() == null || !t.getPaymentMethod().getCode().equals(code)) {
            throw ApiException.conflict("METHOD_MISMATCH", "Transakcija nije placena ovom metodom");
        }
        if (TransactionStatusService.FINAL.contains(t.getStatus())) {
            return false;
        }

        TransactionStatus status = switch (result.status() == null ? "" : result.status()) {
            case "SUCCESS" -> TransactionStatus.SUCCESS;
            case "EXPIRED" -> TransactionStatus.EXPIRED;
            case "FAILED" -> TransactionStatus.FAILED;
            case "PENDING", "INIT" -> null;
            default -> TransactionStatus.ERROR;
        };
        if (status == null) {
            return false; // placanje jos traje
        }
        String reason = "plugin " + code + (result.responseCode() == null ? "" : ", kod " + result.responseCode())
                + " · " + source;
        // iznos i valuta moraju biti isti kao pri inicijalizaciji (specijalni slucaj 1 - promena iznosa)
        if (status == TransactionStatus.SUCCESS && (result.amount() == null
                || t.getAmount().compareTo(result.amount()) != 0 || !t.getCurrency().equals(result.currency()))) {
            log.error("Plugin {} je potvrdio drugi iznos/valutu za transakciju {}", code, t.getId());
            status = TransactionStatus.ERROR;
            reason = "iznos ili valuta se ne poklapaju · " + source;
        }
        t.setStan(result.stan());
        t.setPspTimestamp(result.pspTimestamp());
        t.setGlobalTransactionId(result.globalTransactionId());
        t.setAcquirerTimestamp(result.acquirerTimestamp());
        return statusService.complete(t, status, reason);
    }
}
