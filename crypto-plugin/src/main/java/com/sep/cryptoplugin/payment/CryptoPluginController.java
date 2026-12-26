package com.sep.cryptoplugin.payment;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.sep.cryptoplugin.common.ApiException;
import com.sep.cryptoplugin.common.PluginProperties;
import com.sep.cryptoplugin.common.SignedRequests;
import com.sep.cryptoplugin.payment.Dtos.InitiateRequest;
import com.sep.cryptoplugin.payment.Dtos.InitiateResponse;
import com.sep.cryptoplugin.payment.Dtos.PaymentResult;
import com.sep.cryptoplugin.payment.Dtos.PaymentView;
import com.sep.cryptoplugin.payment.Dtos.RefundRequest;
import com.sep.cryptoplugin.payment.Dtos.RefundResponse;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** Ulazne tacke plugin-a. Pozivi PSP Core-a su potpisani HMAC-om; {@code /public} cita stranica kupca. */
@RestController
@RequiredArgsConstructor
public class CryptoPluginController {

    private final CryptoPaymentService service;
    private final PluginProperties properties;
    private final ObjectMapper objectMapper;

    /** Ugovor plugin-a: PSP Core otvara placanje i dobija adresu stranice za uplatu. */
    @PostMapping(path = "/payments", consumes = MediaType.APPLICATION_JSON_VALUE)
    public InitiateResponse initiate(@RequestBody String body, HttpServletRequest request) {
        verify(request, "/payments", body);
        try {
            return service.initiate(parse(body, InitiateRequest.class));
        } catch (ExternalServiceException e) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RATES_UNAVAILABLE", "Kursna lista nije dostupna");
        }
    }

    /** Ugovor plugin-a: PSP Core proverava status kada rezultat nije stigao (specijalni slucaj 2). */
    @GetMapping("/payments/{transactionId}")
    public PaymentResult status(@PathVariable UUID transactionId, HttpServletRequest request) {
        verify(request, "/payments/" + transactionId, "");
        return service.status(transactionId).orElseThrow(() -> ApiException.notFound("Placanje ne postoji"));
    }

    /** Ugovor plugin-a: PSP Core trazi povracaj placanja (idempotentno po pspTransactionId). */
    @PostMapping(path = "/refunds", consumes = MediaType.APPLICATION_JSON_VALUE)
    public RefundResponse refund(@RequestBody String body, HttpServletRequest request) {
        verify(request, "/refunds", body);
        return service.refund(parse(body, RefundRequest.class));
    }

    /** Podaci za stranicu kupca. Bez prijave: pristup je vezan za nasumican UUID transakcije, kao i checkout. */
    @GetMapping("/public/payments/{transactionId}")
    public PaymentView view(@PathVariable UUID transactionId) {
        return service.view(transactionId);
    }

    private void verify(HttpServletRequest request, String path, String body) {
        SignedRequests.verify(request, properties.pspSharedSecret(), "X-Psp-Timestamp", "X-Psp-Signature",
                path, body, properties.maxClockSkewSeconds());
    }

    private <T> T parse(String body, Class<T> type) {
        try {
            T value = objectMapper.readValue(body, type);
            if (value == null) {
                throw ApiException.badRequest("MALFORMED_REQUEST", "Prazno telo zahteva");
            }
            return value;
        } catch (JacksonException e) {
            throw ApiException.badRequest("MALFORMED_REQUEST", "Telo zahteva nije ispravan JSON");
        }
    }
}
