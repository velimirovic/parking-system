package com.sep.cryptoplugin.payment;

import java.util.HexFormat;

import org.bitcoinj.base.BitcoinNetwork;
import org.bitcoinj.base.ScriptType;
import org.bitcoinj.crypto.ChildNumber;
import org.bitcoinj.crypto.DeterministicKey;
import org.bitcoinj.crypto.HDKeyDerivation;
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

    private DeterministicKey key(String merchantId, int index) {
        int account = Integer.parseUnsignedInt(Hashing.sha256Hex(merchantId).substring(0, 8), 16) & 0x7fffffff;
        return child(child(child(testnetRoot, account, true), 0, false), index, false);
    }

    private static DeterministicKey child(DeterministicKey parent, int number, boolean hardened) {
        return HDKeyDerivation.deriveChildKey(parent, new ChildNumber(number, hardened));
    }
}
