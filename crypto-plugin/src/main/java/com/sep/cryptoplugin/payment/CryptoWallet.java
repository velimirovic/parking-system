package com.sep.cryptoplugin.payment;

import java.util.HexFormat;

import org.bitcoinj.base.Address;
import org.bitcoinj.base.AddressParser;
import org.bitcoinj.base.BitcoinNetwork;
import org.bitcoinj.base.Coin;
import org.bitcoinj.base.ScriptType;
import org.bitcoinj.base.Sha256Hash;
import org.bitcoinj.core.Transaction;
import org.bitcoinj.core.TransactionOutPoint;
import org.bitcoinj.crypto.ChildNumber;
import org.bitcoinj.crypto.DeterministicKey;
import org.bitcoinj.crypto.HDKeyDerivation;
import org.bitcoinj.script.ScriptBuilder;
import org.springframework.stereotype.Component;

import com.sep.cryptoplugin.common.Hashing;
import com.sep.cryptoplugin.common.PluginProperties;

/**
 * HD novcanik (BIP84, {@code m/84'/1'/{klijent}'/0/{index}}). Svaki klijent PSP-a ima svoju granu, a svako placanje
 * svoju adresu, pa se uplata nedvosmisleno vezuje za nalog i kada dva kupca placaju isti iznos.
 * Mreza je uvek testnet: testnet4 koristi isti oblik adresa (tb1...) kao stari testnet.
 */
@Component
public class CryptoWallet {

    static final BitcoinNetwork NETWORK = BitcoinNetwork.TESTNET;

    /** Najmanji izlaz koji mreza prenosi za P2WSH i P2TR; bitcoinj za P2TR ne racuna ovu granicu. */
    private static final long MIN_WITNESS_OUTPUT = 330;

    private final DeterministicKey testnetRoot;

    public CryptoWallet(PluginProperties properties) {
        String seed = properties.walletSeed();
        if (seed == null || !seed.matches("([0-9a-fA-F]{2}){16,64}")) {
            throw new IllegalStateException("Tajna novcanika nije podesena: u .env upisati CRYPTO_WALLET_SEED "
                    + "(generisanje: openssl rand -hex 32)");
        }
        DeterministicKey master = HDKeyDerivation.createMasterPrivateKey(HexFormat.of().parseHex(seed));
        testnetRoot = child(child(master, 84, true), 1, true);
    }

    public String address(String merchantId, int index) {
        return key(merchantId, index).toAddress(ScriptType.P2WPKH, NETWORK).toString();
    }

    public record SignedReturn(String txid, String rawTx) {
    }

    /**
     * Potpisana transakcija koja celu uplatu, umanjenu za naknadu mreze, salje na adresu sa koje je stigla.
     *
     * @return null ako uplata ne pokriva naknadu i najmanji iznos koji mreza prenosi
     */
    SignedReturn signReturn(String merchantId, int index, CryptoDeposit deposit, int feeRate) {
        DeterministicKey key = key(merchantId, index);
        Address to = AddressParser.getDefault(NETWORK).parseAddress(deposit.getSenderAddress());
        Transaction draft = spend(key, deposit, to, deposit.getAmountSats());
        long minOutput = Math.max(MIN_WITNESS_OUTPUT, draft.getOutput(0).getMinNonDustValue().value);
        // potpis moze biti bajt duzi u drugom prolazu
        int size = draft.getVsize() + 1;
        long available = deposit.getAmountSats() - minOutput;
        if (available < size) {
            return null;
        }
        Transaction tx = spend(key, deposit, to, deposit.getAmountSats() - Math.min((long) size * feeRate, available));
        return new SignedReturn(tx.getTxId().toString(), HexFormat.of().formatHex(tx.serialize()));
    }

    private static Transaction spend(DeterministicKey key, CryptoDeposit deposit, Address to, long sats) {
        Transaction tx = new Transaction();
        tx.addOutput(Coin.valueOf(sats), to);
        tx.addSignedInput(new TransactionOutPoint(deposit.getVout(), Sha256Hash.wrap(deposit.getTxid())),
                ScriptBuilder.createP2WPKHOutputScript(key), Coin.valueOf(deposit.getAmountSats()), key);
        return tx;
    }

    private DeterministicKey key(String merchantId, int index) {
        int account = Integer.parseUnsignedInt(Hashing.sha256Hex(merchantId).substring(0, 8), 16) & 0x7fffffff;
        return child(child(child(testnetRoot, account, true), 0, false), index, false);
    }

    private static DeterministicKey child(DeterministicKey parent, int number, boolean hardened) {
        return HDKeyDerivation.deriveChildKey(parent, new ChildNumber(number, hardened));
    }
}
