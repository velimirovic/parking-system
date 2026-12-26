package com.sep.cryptoplugin.payment;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.sep.cryptoplugin.common.PluginProperties;
import com.sep.cryptoplugin.common.SignedRequests;
import com.sep.cryptoplugin.common.SignedRequests.Signed;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/** Slanje konacnog rezultata PSP Core-u; ponavlja se sa rastucim razmakom dok ga Core ne potvrdi. */
@Slf4j
@Component
@RequiredArgsConstructor
public class ResultForwarder {

    static final String CORE_RESULT_PATH = "/internal/plugins/CRYPTO/results";

    private final JdbcTemplate jdbc;
    private final CryptoPaymentRepository payments;
    private final PluginProperties properties;
    private final ObjectMapper objectMapper;

    @Scheduled(fixedDelay = 1_000, initialDelay = 5_000)
    public void run() {
        List<UUID> due = jdbc.queryForList("""
                update crypto_plugin.crypto_payment
                   set core_attempts = core_attempts + 1,
                       next_core_attempt_at = now() + make_interval(secs => least(600, 10 * power(2, least(core_attempts, 6))))
                 where transaction_id in (select transaction_id from crypto_plugin.crypto_payment
                                           where next_core_attempt_at <= now()
                                           order by next_core_attempt_at
                                           limit 50
                                           for update skip locked)
                returning transaction_id
                """, UUID.class);
        due.forEach(this::forward);
    }

    private void forward(UUID transactionId) {
        String body = objectMapper.writeValueAsString(
                CryptoPaymentService.result(payments.findById(transactionId).orElseThrow()));
        Signed signed = SignedRequests.sign(properties.pspSharedSecret(), "POST", CORE_RESULT_PATH, body);
        try {
            int status = HttpCalls.send(HttpRequest.newBuilder(
                            URI.create(PluginProperties.trimSlash(properties.coreBaseUrl()) + CORE_RESULT_PATH))
                    .header("Content-Type", "application/json")
                    .header("X-Psp-Timestamp", signed.timestamp())
                    .header("X-Psp-Signature", signed.signature())
                    .POST(HttpRequest.BodyPublishers.ofString(body))).statusCode();
            if (status / 100 == 2) {
                jdbc.update("""
                        update crypto_plugin.crypto_payment
                           set core_notified_at = now(), next_core_attempt_at = null
                         where transaction_id = ?
                        """, transactionId);
            } else {
                log.warn("PSP Core je odbio rezultat za {} (HTTP {})", transactionId, status);
            }
        } catch (ExternalServiceException e) {
            log.warn("Rezultat za {} nije isporucen PSP Core-u: {}", transactionId, e.getMessage());
        }
    }
}
