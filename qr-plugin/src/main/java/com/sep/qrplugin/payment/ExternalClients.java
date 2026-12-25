package com.sep.qrplugin.payment;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

import org.springframework.stereotype.Component;

import com.sep.qrplugin.common.PluginProperties;
import com.sep.qrplugin.common.SignedRequests;
import com.sep.qrplugin.common.SignedRequests.Signed;
import com.sep.qrplugin.payment.Dtos.BankCreateRequest;
import com.sep.qrplugin.payment.Dtos.BankCreateResponse;
import com.sep.qrplugin.payment.Dtos.BankRefundRequest;
import com.sep.qrplugin.payment.Dtos.BankRefundResponse;
import com.sep.qrplugin.payment.Dtos.BankStatus;
import com.sep.qrplugin.payment.Dtos.PaymentResult;

import tools.jackson.databind.ObjectMapper;

/**
 * Pozivi ka banci (HMAC kljuc PSP-banka, zaglavlja X-Timestamp / X-Signature) i ka PSP Core-u
 * (deljena tajna plugin-ova, zaglavlja X-Psp-Timestamp / X-Psp-Signature). Kratki timeout-i:
 * spora banka ili Core ne smeju da zadrze nit plugin-a.
 */
@Component
public class ExternalClients {

    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    public static final String CORE_RESULT_PATH = "/internal/plugins/QR/results";

    private final PluginProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public ExternalClients(PluginProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /** Koraci 2-3: zahtev banci za PAYMENT_URL (stranica sa IPS QR kodom) i PAYMENT_ID. */
    public Response<BankCreateResponse> createBankPayment(BankCreateRequest request) throws Exception {
        return postToBank("/payment-requests", request, BankCreateResponse.class);
    }

    /** Povracaj odobrenog placanja (banka vraca isti odgovor na ponovljen zahtev). */
    public Response<BankRefundResponse> refundBankPayment(BankRefundRequest request) throws Exception {
        return postToBank("/payment-requests/refund", request, BankRefundResponse.class);
    }

    private <T> Response<T> postToBank(String path, Object request, Class<T> responseType) throws Exception {
        String body = objectMapper.writeValueAsString(request);
        Signed signed = SignedRequests.sign(properties.bankHmacSecret(), "POST", path, body);
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create(PluginProperties.trimSlash(properties.bankBaseUrl()) + path))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("X-Timestamp", signed.timestamp())
                .header("X-Signature", signed.signature())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.ofString());
        return new Response<>(response.statusCode(), response.statusCode() / 100 == 2
                ? objectMapper.readValue(response.body(), responseType) : null, response.body());
    }

    /** Provera statusa kod banke po MERCHANT_ID + STAN + PSP_TIMESTAMP. */
    public Response<BankStatus> bankStatus(String bankMerchantId, String stan, Instant pspTimestamp) throws Exception {
        Signed signed = SignedRequests.sign(properties.bankHmacSecret(), "GET", "/payment-requests/status", "");
        String query = "merchant_id=" + enc(bankMerchantId) + "&stan=" + enc(stan) + "&psp_timestamp="
                + enc(pspTimestamp.toString());
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(
                        PluginProperties.trimSlash(properties.bankBaseUrl()) + "/payment-requests/status?" + query))
                .timeout(TIMEOUT)
                .header("X-Timestamp", signed.timestamp())
                .header("X-Signature", signed.signature())
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        return new Response<>(response.statusCode(), response.statusCode() / 100 == 2
                ? objectMapper.readValue(response.body(), BankStatus.class) : null, response.body());
    }

    /** Konacan rezultat ka PSP Core-u. */
    public int sendResult(PaymentResult result) throws Exception {
        String body = objectMapper.writeValueAsString(result);
        Signed signed = SignedRequests.sign(properties.pspSharedSecret(), "POST", CORE_RESULT_PATH, body);
        return client.send(HttpRequest.newBuilder(
                        URI.create(PluginProperties.trimSlash(properties.coreBaseUrl()) + CORE_RESULT_PATH))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("X-Psp-Timestamp", signed.timestamp())
                .header("X-Psp-Signature", signed.signature())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public record Response<T>(int status, T body, String raw) {
    }
}
