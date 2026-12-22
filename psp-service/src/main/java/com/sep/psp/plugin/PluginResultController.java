package com.sep.psp.plugin;

import java.time.Instant;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.sep.psp.common.config.PaymentProperties;
import com.sep.psp.common.crypto.Hmac;
import com.sep.psp.common.exception.ApiException;
import com.sep.psp.plugin.PluginDtos.PluginResult;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Plugin javlja konacan rezultat placanja. Core cuva STAN, GLOBAL_TRANSACTION_ID i ACQUIRER_TIMESTAMP,
 * zatvara transakciju i u istoj DB transakciji upisuje webhook za klijenta (outbox).
 * Ponovljen rezultat ne menja nista (idempotentno), pa plugin sme da ga salje dok ne dobije 2xx.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class PluginResultController {

    private final PluginResultService resultService;
    private final PaymentProperties properties;
    private final ObjectMapper objectMapper;

    @PostMapping(path = "/internal/plugins/{code}/results", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> result(@PathVariable String code, @RequestBody String body, HttpServletRequest request) {
        verify(request, "/internal/plugins/" + code + "/results", body);
        PluginResult result;
        try {
            result = objectMapper.readValue(body, PluginResult.class);
        } catch (JacksonException e) {
            throw ApiException.badRequest("MALFORMED_REQUEST", "Telo zahteva nije ispravan JSON");
        }
        if (result == null || result.pspTransactionId() == null) {
            throw ApiException.badRequest("MALFORMED_REQUEST", "Nedostaje psp_transaction_id");
        }
        resultService.apply(code, result, "obaveštenje plugin-a");
        return ResponseEntity.noContent().build();
    }

    private void verify(HttpServletRequest request, String path, String body) {
        String timestamp = request.getHeader(PaymentPluginClient.HEADER_TIMESTAMP);
        String signature = request.getHeader(PaymentPluginClient.HEADER_SIGNATURE);
        boolean fresh;
        try {
            fresh = timestamp != null
                    && Math.abs(Instant.now().getEpochSecond() - Long.parseLong(timestamp)) <= properties.maxClockSkewSeconds();
        } catch (NumberFormatException e) {
            fresh = false;
        }
        if (!fresh || !Hmac.matches(Hmac.sha256Hex(properties.pluginSharedSecret(),
                Hmac.canonicalRequest(timestamp, request.getMethod(), path, body)), signature)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Neispravan potpis plugin-a");
        }
    }
}
