package com.sep.cryptoplugin.payment;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Spoljni HTTP pozivi sa kratkim timeout-om; spor servis ne sme da zadrzi nit plugin-a. */
final class HttpCalls {

    private static final Duration TIMEOUT = Duration.ofSeconds(6);
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private HttpCalls() {
    }

    static HttpResponse<String> send(HttpRequest.Builder request) {
        HttpRequest built = request.timeout(TIMEOUT).build();
        try {
            return CLIENT.send(built, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new ExternalServiceException(built.uri().getHost() + " nije dostupan", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ExternalServiceException("Poziv je prekinut", e);
        }
    }
}
