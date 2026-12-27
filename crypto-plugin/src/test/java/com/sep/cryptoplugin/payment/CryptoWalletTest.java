package com.sep.cryptoplugin.payment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.util.HexFormat;

import org.bitcoinj.base.AddressParser;
import org.bitcoinj.base.Coin;
import org.bitcoinj.core.Transaction;
import org.bitcoinj.script.Script;
import org.bitcoinj.script.ScriptBuilder;
import org.junit.jupiter.api.Test;

import com.sep.cryptoplugin.common.PluginProperties;

class CryptoWalletTest {

    private static final String SENDER = "tb1qp0we5epypgj4acd2c4au58045ruud2pd6heuee";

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
    void povracajTrosiUplatuIUmanjujeSeZaNaknadu() {
        CryptoDeposit d = deposit(1434);
        Transaction tx = Transaction.read(ByteBuffer.wrap(HexFormat.of().parseHex(
                wallet().signReturn("MRC-00042", 7, d, 1).rawTx())));

        assertEquals(d.getTxid(), tx.getInput(0).getOutpoint().hash().toString());
        assertEquals(SENDER, tx.getOutput(0).getScriptPubKey().getToAddress(CryptoWallet.NETWORK).toString());
        long fee = 1434 - tx.getOutput(0).getValue().value;
        assertTrue(fee >= tx.getVsize() && fee <= tx.getVsize() + 2, "naknada " + fee);

        // potpis mora da vazi za adresu na koju je kupac uplatio
        Script paidTo = ScriptBuilder.createOutputScript(AddressParser.getDefault(CryptoWallet.NETWORK)
                .parseAddress(wallet().address("MRC-00042", 7)));
        tx.getInput(0).getScriptSig().correctlySpends(tx, 0, tx.getInput(0).getWitness(), Coin.valueOf(1434), paidTo,
                Script.ALL_VERIFY_FLAGS);
    }

    @Test
    void skupaMrezaNeTrosiCeluUplatuAPremalaUplataSeNeVraca() {
        Transaction tx = Transaction.read(ByteBuffer.wrap(HexFormat.of().parseHex(
                wallet().signReturn("MRC-00042", 7, deposit(1434), 1000).rawTx())));
        assertEquals(330, tx.getOutput(0).getValue().value);
        assertNull(wallet().signReturn("MRC-00042", 7, deposit(400), 1));
    }

    private static CryptoDeposit deposit(long sats) {
        CryptoDeposit d = new CryptoDeposit();
        d.setTxid("2714fb2ac536420857e35d53876f904fa29c3216ad8509c3eb3ffc3a9e6d75dd");
        d.setVout(1);
        d.setAmountSats(sats);
        d.setSenderAddress(SENDER);
        return d;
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
