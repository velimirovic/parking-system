package com.sep.cryptoplugin.payment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

import com.sep.cryptoplugin.common.PluginProperties;

class CryptoWalletTest {

    static PluginProperties properties(String seed) {
        return new PluginProperties("tajna", "http://core", "http://psp", "http://mempool", "http://kurs",
                "Bitcoin testnet4", seed, 300, 15, 1, 10, 546);
    }

    static CryptoWallet wallet() {
        return new CryptoWallet(properties("000102030405060708090a0b0c0d0e0f"));
    }

    @Test
    void adresaJeIstaZaIstoPlacanjeARazlicitaZaDrugo() {
        String address = wallet().address("MRC-00042", 7);
        assertTrue(address.startsWith("tb1q"));
        assertEquals(address, wallet().address("MRC-00042", 7));
        assertNotEquals(address, wallet().address("MRC-00042", 8));
        assertNotEquals(address, wallet().address("MRC-00043", 7));
    }

    @Test
    void bezTajneNovcanikaPluginSeNePokrece() {
        assertThrows(IllegalStateException.class, () -> new CryptoWallet(properties("")));
    }

    @Test
    void iznosSeZaokruzujeNavise() {
        // 120 RSD po kursu 8.371.916,32725 RSD = 1433,36... sat
        assertEquals(1434, ExchangeRates.toSats(new BigDecimal("120.00"), new BigDecimal("8371916.32725")));
        assertEquals("0.00001434", ExchangeRates.toBtc(1434).toPlainString());
    }
}
