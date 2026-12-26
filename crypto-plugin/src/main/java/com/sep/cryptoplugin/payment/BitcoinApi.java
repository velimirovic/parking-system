package com.sep.cryptoplugin.payment;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

import com.sep.cryptoplugin.common.PluginProperties;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Citanje testne mreze i slanje transakcija preko Esplora API-ja (mempool.space). */
@Component
@RequiredArgsConstructor
public class BitcoinApi {

    private final PluginProperties properties;
    private final ObjectMapper objectMapper;

    /** Izlaz transakcije koji uplacuje na trazenu adresu; blockHeight i blockTime su null dok nije u bloku. */
    public record ChainOutput(String txid, int vout, long sats, String sender, Integer blockHeight, Instant blockTime) {
    }

    // shortcut: cita prvu stranu (do 50 nepotvrdjenih i 25 potvrdjenih), dovoljno jer adresa sluzi jednom placanju
    public List<ChainOutput> outputsTo(String address) {
        List<ChainOutput> outputs = new ArrayList<>();
        for (JsonNode tx : json("/api/address/" + address + "/txs")) {
            JsonNode status = tx.path("status");
            boolean confirmed = status.path("confirmed").asBoolean(false);
            // povracaj ide na adresu prvog ulaza
            String sender = tx.path("vin").path(0).path("prevout").path("scriptpubkey_address").asString("");
            JsonNode vout = tx.path("vout");
            for (int i = 0; i < vout.size(); i++) {
                if (address.equals(vout.get(i).path("scriptpubkey_address").asString(""))) {
                    outputs.add(new ChainOutput(tx.path("txid").asString(), i, vout.get(i).path("value").asLong(),
                            sender.isEmpty() ? null : sender,
                            confirmed ? status.path("block_height").asInt() : null,
                            confirmed ? Instant.ofEpochSecond(status.path("block_time").asLong()) : null));
                }
            }
        }
        return outputs;
    }

    public int tipHeight() {
        return json("/api/blocks/tip/height").asInt();
    }

    /** Kada je mreza prvi put videla nepotvrdjenu transakciju; null ako je vec u bloku ili nepoznata. */
    public Instant mempoolTime(String txid) {
        long seconds = json("/api/v1/transaction-times?txId%5B%5D=" + txid).path(0).asLong(0);
        return seconds == 0 ? null : Instant.ofEpochSecond(seconds);
    }

    /** Naknada u sat/vB koja se ocekuje da udje u jedan od narednih blokova. */
    public int feeRate() {
        return Math.max(1, json("/api/v1/fees/recommended").path("halfHourFee").asInt(1));
    }

    /** @return null ako mreza ne poznaje transakciju, inace da li je u bloku */
    public Boolean confirmed(String txid) {
        HttpResponse<String> response = HttpCalls.send(HttpRequest.newBuilder(uri("/api/tx/" + txid + "/status")));
        if (response.statusCode() == 404) {
            return null;
        }
        if (response.statusCode() != 200) {
            throw new ExternalServiceException("Blockchain API je vratio HTTP " + response.statusCode(), null);
        }
        return objectMapper.readTree(response.body()).path("confirmed").asBoolean(false);
    }

    public void broadcast(String rawTx) {
        HttpResponse<String> response = HttpCalls.send(HttpRequest.newBuilder(uri("/api/tx"))
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(rawTx)));
        if (response.statusCode() != 200) {
            throw new ExternalServiceException("Mreza je odbila transakciju: " + response.body(), null);
        }
    }

    private JsonNode json(String path) {
        HttpResponse<String> response = HttpCalls.send(HttpRequest.newBuilder(uri(path)));
        if (response.statusCode() != 200) {
            throw new ExternalServiceException("Blockchain API je vratio HTTP " + response.statusCode(), null);
        }
        return objectMapper.readTree(response.body());
    }

    private URI uri(String path) {
        return URI.create(PluginProperties.trimSlash(properties.mempoolBaseUrl()) + path);
    }
}
