package com.sep.psp.plugin;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.sep.psp.common.config.PaymentProperties;
import com.sep.psp.common.crypto.Hmac;
import com.sep.psp.paymentmethod.PaymentMethod;
import com.sep.psp.plugin.PluginDtos.InitiateRequest;
import com.sep.psp.plugin.PluginDtos.InitiateResponse;
import com.sep.psp.plugin.PluginDtos.PluginResult;
import com.sep.psp.plugin.PluginDtos.RefundRequest;
import com.sep.psp.plugin.PluginDtos.RefundResponse;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * HTTP klijent ka plugin servisima. Adresa plugin-a dolazi iz tabele PAYMENT_METHOD, pa se nova metoda
 * placanja dodaje registracijom servisa, bez izmene koda Core-a.
 */
@Slf4j
@Component
public class PaymentPluginClient {

    public static final String HEADER_TIMESTAMP = "X-Psp-Timestamp";
    public static final String HEADER_SIGNATURE = "X-Psp-Signature";
    static final String INITIATE_PATH = "/payments";
    static final String REFUND_PATH = "/refunds";

    private final PaymentProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient client;

    public PaymentPluginClient(PaymentProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    public InitiateResponse initiate(PaymentMethod method, InitiateRequest request) {
        return post(method, INITIATE_PATH, request, request.pspTransactionId(), InitiateResponse.class);
    }

    public RefundResponse refund(PaymentMethod method, RefundRequest request) {
        return post(method, REFUND_PATH, request, request.pspTransactionId(), RefundResponse.class);
    }

    private <T> T post(PaymentMethod method, String path, Object request, UUID transactionId, Class<T> responseType) {
        String body = objectMapper.writeValueAsString(request);
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        String signature = Hmac.sha256Hex(properties.pluginSharedSecret(),
                Hmac.canonicalRequest(timestamp, "POST", path, body));
        try {
            HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(baseUrl(method) + path))
                    .timeout(Duration.ofMillis(properties.pluginTimeoutMillis()))
                    .header("Content-Type", "application/json")
                    .header(HEADER_TIMESTAMP, timestamp)
                    .header(HEADER_SIGNATURE, signature)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = client.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                log.warn("Plugin {} je vratio HTTP {} za transakciju {}", method.getCode(), response.statusCode(),
                        transactionId);
                throw new PluginUnavailableException(method.getCode());
            }
            return objectMapper.readValue(response.body(), responseType);
        } catch (HttpTimeoutException e) {
            log.warn("Plugin {} nije odgovorio na vreme (transakcija {})", method.getCode(), transactionId);
            throw new PluginUnavailableException(method.getCode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PluginUnavailableException(method.getCode());
        } catch (PluginUnavailableException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Plugin {} nije dostupan ({}): {}", method.getCode(), method.getPluginBaseUrl(), e.toString());
            throw new PluginUnavailableException(method.getCode());
        }
    }

    /**
     * Provera statusa placanja kod plugin-a (GET /payments/{id}, potpisano HMAC-om, prazno telo).
     *
     * @return rezultat, ili prazno ako plugin ne poznaje placanje (404)
     * @throws PluginUnavailableException ako plugin nije dostupan ili je vratio gresku
     */
    public Optional<PluginResult> status(PaymentMethod method, UUID transactionId) {
        String path = INITIATE_PATH + "/" + transactionId;
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        String signature = Hmac.sha256Hex(properties.pluginSharedSecret(),
                Hmac.canonicalRequest(timestamp, "GET", path, ""));
        try {
            HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(baseUrl(method) + path))
                    .timeout(Duration.ofMillis(properties.pluginTimeoutMillis()))
                    .header(HEADER_TIMESTAMP, timestamp)
                    .header(HEADER_SIGNATURE, signature)
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return Optional.empty();
            }
            if (response.statusCode() / 100 != 2) {
                log.warn("Plugin {} je vratio HTTP {} na proveru statusa {}", method.getCode(), response.statusCode(),
                        transactionId);
                throw new PluginUnavailableException(method.getCode());
            }
            return Optional.ofNullable(objectMapper.readValue(response.body(), PluginResult.class));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PluginUnavailableException(method.getCode());
        } catch (PluginUnavailableException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Provera statusa kod plugin-a {} nije uspela ({}): {}", method.getCode(), transactionId, e.toString());
            throw new PluginUnavailableException(method.getCode());
        }
    }

    private static String baseUrl(PaymentMethod method) {
        String url = method.getPluginBaseUrl();
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    public static class PluginUnavailableException extends RuntimeException {
        public PluginUnavailableException(String code) {
            super("Plugin " + code + " nije dostupan");
        }
    }
}
